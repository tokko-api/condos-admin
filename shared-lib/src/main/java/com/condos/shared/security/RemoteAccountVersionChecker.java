package com.condos.shared.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S4-02 (SEC-12, parte): consulta {@code GET /internal/accounts/{sub}/version} de auth-api (red de Docker,
 * {@code X-Internal-Secret} del par servicio → auth-api) y guarda la respuesta por {@code sub} durante
 * {@code ttl} (30 s por defecto; una sesión revocada deja de servir en ≤ ttl).
 * <ul>
 *   <li>Entrada vigente en caché → se decide con ella, sin llamar a auth-api.</li>
 *   <li>auth-api responde 404 (la cuenta no existe) → se rechaza y se guarda ese resultado.</li>
 *   <li>auth-api no responde o responde otra cosa → <b>fail-closed</b>: se rechaza el token y se loguea WARN
 *       (sin el secreto ni el token).</li>
 * </ul>
 * S4-05 (S4-SEC-01): durante una caída de auth-api cada petición ya no espera el timeout completo:
 * <ul>
 *   <li><b>Caché negativa</b>: un fallo se recuerda {@code failureTtl} (5 s por defecto); mientras siga vigente
 *       se rechaza al instante (sigue siendo fail-closed).</li>
 *   <li><b>Single-flight</b>: las peticiones simultáneas del mismo {@code sub} comparten una sola llamada.</li>
 *   <li>Timeouts HTTP cortos y configurables (conexión ≤ 1 s, lectura ≤ 2 s).</li>
 * </ul>
 */
public class RemoteAccountVersionChecker implements AccountVersionChecker {

    private static final Logger log = LoggerFactory.getLogger(RemoteAccountVersionChecker.class);
    private static final Pattern VERSION = Pattern.compile("\"version\"\\s*:\\s*(\\d+)");
    /** Por encima de este tamaño se purgan las entradas vencidas (y si no basta, todo). */
    static final int MAX_ENTRIES = 10_000;
    /** Versión "infinita" para una cuenta inexistente: ningún token la alcanza. */
    static final long UNKNOWN_ACCOUNT = Long.MAX_VALUE;
    /** Ventana por defecto de la caché negativa. */
    public static final Duration DEFAULT_FAILURE_TTL = Duration.ofSeconds(5);
    /** Topes de los timeouts HTTP (S4-SEC-01). */
    public static final Duration MAX_CONNECT_TIMEOUT = Duration.ofSeconds(1);
    public static final Duration MAX_READ_TIMEOUT = Duration.ofSeconds(2);

    /** Fuente de la versión actual: devuelve la versión, {@code null} si la cuenta no existe, o lanza si falla. */
    @FunctionalInterface
    public interface VersionSource {
        Long fetch(String subject) throws Exception;
    }

    /** {@code failed}: auth-api no pudo confirmar (caché negativa) → se rechaza mientras siga vigente. */
    private record Entry(long version, Instant expiresAt, boolean failed) {}

    private final VersionSource source;
    private final Duration ttl;
    private final Duration failureTtl;
    private final Clock clock;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Entry>> inFlight = new ConcurrentHashMap<>();

    public RemoteAccountVersionChecker(VersionSource source, Duration ttl, Clock clock) {
        this(source, ttl, DEFAULT_FAILURE_TTL, clock);
    }

    public RemoteAccountVersionChecker(VersionSource source, Duration ttl, Duration failureTtl, Clock clock) {
        this.source = source;
        this.ttl = ttl;
        this.failureTtl = failureTtl;
        this.clock = clock;
    }

    /** Cliente HTTP real contra auth-api con los timeouts por defecto (1 s / 2 s). */
    public static RemoteAccountVersionChecker http(String authApiBaseUrl, String internalSecret, Duration ttl) {
        return http(authApiBaseUrl, internalSecret, ttl, MAX_CONNECT_TIMEOUT, MAX_READ_TIMEOUT, DEFAULT_FAILURE_TTL);
    }

    /** Cliente HTTP real contra auth-api; los timeouts se acotan a 1 s (conexión) y 2 s (lectura). */
    public static RemoteAccountVersionChecker http(String authApiBaseUrl, String internalSecret, Duration ttl,
                                                   Duration connectTimeout, Duration readTimeout, Duration failureTtl) {
        Duration connect = clamp(connectTimeout, MAX_CONNECT_TIMEOUT);
        Duration read = clamp(readTimeout, MAX_READ_TIMEOUT);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(connect)
                .proxy(HttpClient.Builder.NO_PROXY) // red interna de Docker
                .build();
        String base = authApiBaseUrl.endsWith("/") ? authApiBaseUrl.substring(0, authApiBaseUrl.length() - 1) : authApiBaseUrl;
        VersionSource source = subject -> {
            String path = "/internal/accounts/" + URLEncoder.encode(subject, StandardCharsets.UTF_8) + "/version";
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(read)
                    .header(InternalSecretFilter.HEADER, internalSecret)
                    .GET().build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 404) return null;
            if (res.statusCode() != 200) throw new IllegalStateException("auth-api respondió " + res.statusCode());
            return parseVersion(res.body());
        };
        return new RemoteAccountVersionChecker(source, ttl, failureTtl, Clock.systemUTC());
    }

    static Duration clamp(Duration d, Duration max) {
        if (d == null || d.isNegative() || d.isZero() || d.compareTo(max) > 0) return max;
        return d;
    }

    static long parseVersion(String body) {
        Matcher m = VERSION.matcher(body == null ? "" : body);
        if (!m.find()) throw new IllegalStateException("respuesta de auth-api sin version");
        return Long.parseLong(m.group(1));
    }

    @Override
    public boolean isCurrent(String subject, long tokenVersion) {
        if (subject == null || subject.isBlank()) return false;
        Entry e = cache.get(subject);
        if (e == null || !clock.instant().isBefore(e.expiresAt())) {
            e = load(subject);
        }
        return !e.failed() && tokenVersion >= e.version();
    }

    /** Single-flight: el primer hilo de un {@code sub} consulta a auth-api; los simultáneos esperan su resultado. */
    private Entry load(String subject) {
        CompletableFuture<Entry> mine = new CompletableFuture<>();
        CompletableFuture<Entry> running = inFlight.putIfAbsent(subject, mine);
        if (running != null) return running.join(); // siempre se completa normalmente (ver abajo)
        try {
            Instant now = clock.instant();
            Entry cached = cache.get(subject); // otro hilo pudo terminar justo antes
            Entry result = (cached != null && now.isBefore(cached.expiresAt())) ? cached : fetch(subject, now);
            mine.complete(result);
            return result;
        } catch (RuntimeException ex) {
            Entry failed = new Entry(UNKNOWN_ACCOUNT, clock.instant(), true); // fail-closed, sin cachear
            mine.complete(failed);
            throw ex;
        } finally {
            inFlight.remove(subject, mine);
        }
    }

    private Entry fetch(String subject, Instant now) {
        Entry e;
        try {
            Long current = source.fetch(subject);
            e = new Entry(current == null ? UNKNOWN_ACCOUNT : current, now.plus(ttl), false);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Entry(UNKNOWN_ACCOUNT, now, true); // interrupción local: se rechaza sin caché negativa
        } catch (Exception ex) {
            log.warn("No se pudo confirmar la versión de la cuenta con auth-api ({}); se rechaza el token (fail-closed)",
                    ex.getClass().getSimpleName());
            e = new Entry(UNKNOWN_ACCOUNT, now.plus(failureTtl), true);
        }
        if (cache.size() >= MAX_ENTRIES) purge(now);
        cache.put(subject, e);
        return e;
    }

    private void purge(Instant now) {
        cache.values().removeIf(x -> !now.isBefore(x.expiresAt()));
        if (cache.size() >= MAX_ENTRIES) cache.clear();
    }

    int cacheSize() {
        return cache.size();
    }
}
