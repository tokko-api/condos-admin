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
 */
public class RemoteAccountVersionChecker implements AccountVersionChecker {

    private static final Logger log = LoggerFactory.getLogger(RemoteAccountVersionChecker.class);
    private static final Pattern VERSION = Pattern.compile("\"version\"\\s*:\\s*(\\d+)");
    /** Por encima de este tamaño se purgan las entradas vencidas (y si no basta, todo). */
    static final int MAX_ENTRIES = 10_000;
    /** Versión "infinita" para una cuenta inexistente: ningún token la alcanza. */
    static final long UNKNOWN_ACCOUNT = Long.MAX_VALUE;

    /** Fuente de la versión actual: devuelve la versión, {@code null} si la cuenta no existe, o lanza si falla. */
    @FunctionalInterface
    public interface VersionSource {
        Long fetch(String subject) throws Exception;
    }

    private record Entry(long version, Instant expiresAt) {}

    private final VersionSource source;
    private final Duration ttl;
    private final Clock clock;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    public RemoteAccountVersionChecker(VersionSource source, Duration ttl, Clock clock) {
        this.source = source;
        this.ttl = ttl;
        this.clock = clock;
    }

    /** Cliente HTTP real contra auth-api. */
    public static RemoteAccountVersionChecker http(String authApiBaseUrl, String internalSecret, Duration ttl) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .proxy(HttpClient.Builder.NO_PROXY) // red interna de Docker
                .build();
        String base = authApiBaseUrl.endsWith("/") ? authApiBaseUrl.substring(0, authApiBaseUrl.length() - 1) : authApiBaseUrl;
        VersionSource source = subject -> {
            String path = "/internal/accounts/" + URLEncoder.encode(subject, StandardCharsets.UTF_8) + "/version";
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(2))
                    .header(InternalSecretFilter.HEADER, internalSecret)
                    .GET().build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 404) return null;
            if (res.statusCode() != 200) throw new IllegalStateException("auth-api respondió " + res.statusCode());
            return parseVersion(res.body());
        };
        return new RemoteAccountVersionChecker(source, ttl, Clock.systemUTC());
    }

    static long parseVersion(String body) {
        Matcher m = VERSION.matcher(body == null ? "" : body);
        if (!m.find()) throw new IllegalStateException("respuesta de auth-api sin version");
        return Long.parseLong(m.group(1));
    }

    @Override
    public boolean isCurrent(String subject, long tokenVersion) {
        if (subject == null || subject.isBlank()) return false;
        Instant now = clock.instant();
        Entry e = cache.get(subject);
        if (e == null || !now.isBefore(e.expiresAt())) {
            Long current;
            try {
                current = source.fetch(subject);
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                log.warn("No se pudo confirmar la versión de la cuenta con auth-api ({}); se rechaza el token (fail-closed)",
                        ex.getClass().getSimpleName());
                return false;
            }
            e = new Entry(current == null ? UNKNOWN_ACCOUNT : current, now.plus(ttl));
            if (cache.size() >= MAX_ENTRIES) purge(now);
            cache.put(subject, e);
        }
        return tokenVersion >= e.version();
    }

    private void purge(Instant now) {
        cache.values().removeIf(x -> !now.isBefore(x.expiresAt()));
        if (cache.size() >= MAX_ENTRIES) cache.clear();
    }

    int cacheSize() {
        return cache.size();
    }
}
