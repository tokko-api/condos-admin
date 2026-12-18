package com.condos.shared.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * JWT util compartido:
 * - Nuevo formato: claims { email, orgs:[{orgId, role}], ver }
 * - Retrocompatibilidad: método generate(userId, email, orgId, roles) (DEPRECATED)
 */
@Service
public class JwtService {

    @Value("${app.security.jwt.secret}")  private String secret;
    @Value("${app.security.jwt.issuer}")  private String issuer;
    @Value("${app.security.jwt.expires-minutes}") private long expMin;

    /**
     * S4-02 (SEC-12, parte): verificación del claim {@code ver} contra el {@code accountVersion} actual.
     * <ul>
     *   <li>{@code remote} (por defecto): pregunta a auth-api ({@code auth.api.internal-url}) con el secreto del
     *       par ({@code app.security.account-version.secret}); sin URL o sin secreto el servicio no arranca.</li>
     *   <li>{@code local}: auth-api, que aporta su propio {@link AccountVersionChecker} (lee su colección).</li>
     *   <li>{@code off}: sin verificación (solo pruebas); se loguea WARN al arrancar.</li>
     * </ul>
     */
    @Value("${app.security.account-version.mode:remote}") private String versionMode;
    @Value("${auth.api.internal-url:}") private String authApiInternalUrl;
    @Value("${app.security.account-version.secret:}") private String versionSecret;
    @Value("${app.security.account-version.cache-seconds:30}") private long versionCacheSeconds;
    /** S4-05 (S4-SEC-01): timeouts hacia auth-api (topes 1000/2000 ms) y ventana de la caché negativa. */
    @Value("${app.security.account-version.connect-timeout-ms:1000}") private long versionConnectTimeoutMs;
    @Value("${app.security.account-version.read-timeout-ms:2000}") private long versionReadTimeoutMs;
    @Value("${app.security.account-version.failure-cache-seconds:5}") private long versionFailureCacheSeconds;

    private AccountVersionChecker versionChecker;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(JwtService.class);

    /** Un {@link AccountVersionChecker} declarado como bean (auth-api, o un doble en pruebas) tiene prioridad. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAccountVersionChecker(AccountVersionChecker checker) {
        this.versionChecker = checker;
    }

    /** S2-02: HS256 exige una llave de al menos 32 bytes; sin JWT_SECRET (o corto) el servicio no arranca. */
    public static final int MIN_SECRET_BYTES = 32;

    @jakarta.annotation.PostConstruct
    void validateSecret() {
        InternalSecretFilter.requireSecret("JWT_SECRET", secret, MIN_SECRET_BYTES);
        initVersionCheck();
    }

    void initVersionCheck() {
        String mode = versionMode == null ? "remote" : versionMode.trim().toLowerCase(java.util.Locale.ROOT);
        switch (mode) {
            case "off" -> {
                versionChecker = null;
                log.warn("Verificación de versión de cuenta (ver) DESACTIVADA: las sesiones no se revocan. Solo para pruebas.");
            }
            case "local" -> {
                if (versionChecker == null) {
                    throw new IllegalStateException("app.security.account-version.mode=local requiere un AccountVersionChecker");
                }
            }
            case "remote" -> {
                if (versionChecker != null) return;
                if (authApiInternalUrl == null || authApiInternalUrl.isBlank()) {
                    throw new IllegalStateException("AUTH_API_INTERNAL_URL (auth.api.internal-url) es obligatorio para verificar sesiones");
                }
                InternalSecretFilter.requireSecret("app.security.account-version.secret (INTERNAL_AUTH_*_SECRET)",
                        versionSecret, InternalSecretFilter.MIN_SECRET_BYTES);
                long seconds = Math.max(1, Math.min(60, versionCacheSeconds)); // ≤ 60 s por criterio de S4-02
                long failureSeconds = Math.max(1, Math.min(seconds, versionFailureCacheSeconds));
                versionChecker = RemoteAccountVersionChecker.http(authApiInternalUrl, versionSecret, Duration.ofSeconds(seconds),
                        Duration.ofMillis(versionConnectTimeoutMs), Duration.ofMillis(versionReadTimeoutMs),
                        Duration.ofSeconds(failureSeconds));
            }
            default -> throw new IllegalStateException("app.security.account-version.mode inválido: " + mode);
        }
    }

    // ========= NUEVO formato (multi-org + version) =========

    /**
     * Genera un JWT con múltiples organizaciones activas y número de versión.
     * Claims:
     *   email: String
     *   orgs : List<{orgId:String, role:String}>
     *   ver  : long (accountVersion para invalidar tokens viejos)
     */
    public String generate(String userId, String email, List<OrgRole> activeOrgs, long version) {
        var now = new Date();
        var expiry = Date.from(Instant.now().plus(Duration.ofMinutes(expMin)));

        Map<String, Object> claims = new HashMap<>();
        claims.put("email", email);
        claims.put("orgs", activeOrgs == null ? List.of() :
                activeOrgs.stream().map(o -> Map.of("orgId", o.orgId(), "role", o.role())).toList());
        claims.put("ver", version);

        return Jwts.builder()
                .issuer(issuer)
                .subject(userId)
                .claims(claims)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(key(), Jwts.SIG.HS256)
                .compact();
    }

    // ========= LEGACY (mantener mientras migras servicios) =========

    /**
     * @deprecated Usa {@link #generate(String, String, List, long)} con orgs y ver.
     */
    @Deprecated
    public String generate(String userId, String email, String orgId, Collection<String> roles) {
        var now = new Date();
        var expiry = Date.from(Instant.now().plus(Duration.ofMinutes(expMin)));

        Map<String, Object> claims = new HashMap<>();
        claims.put("email", email);
        claims.put("roles", roles == null ? List.of() : roles);
        claims.put("orgId", orgId);

        return Jwts.builder()
                .issuer(issuer)
                .subject(userId)
                .claims(claims)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(key(), Jwts.SIG.HS256)
                .compact();
    }

    // ========= Parse / helpers =========

    public Jws<Claims> parse(String token) {
        // S4-01: API de JJWT 0.12 (verifyWith + parseSignedClaims); solo HS256 con la llave compartida.
        Jws<Claims> jws = Jwts.parser()
                .requireIssuer(issuer)
                .verifyWith(key())
                .build()
                .parseSignedClaims(token);
        // S4-02: firma válida no basta; la versión de la cuenta debe seguir vigente (sesión no revocada).
        if (versionChecker != null && !versionChecker.isCurrent(jws.getPayload().getSubject(), extractVersion(jws))) {
            throw new RevokedTokenException("La sesión fue revocada");
        }
        return jws;
    }

    private SecretKey key() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    // --- Helpers LEGACY ---
    public List<String> extractRoles(Jws<Claims> jws) {
        Object roles = jws.getPayload().get("roles");
        return (roles instanceof List<?> l) ? l.stream().map(String::valueOf).toList() : List.of();
    }

    public String extractOrgId(Jws<Claims> jws) {
        return jws.getPayload().get("orgId", String.class);
    }

    public JwtPayload toPayload(Jws<Claims> jws) {
        // Mantiene compatibilidad con el payload viejo (orgId + roles)
        String sub   = jws.getPayload().getSubject();
        String orgId = extractOrgId(jws);
        List<String> roles = extractRoles(jws);
        return new JwtPayload(sub, orgId, roles);
    }

    // --- Helpers NUEVO formato ---
    public List<OrgRole> extractOrgRoles(Jws<Claims> jws) {
        Object orgs = jws.getPayload().get("orgs");
        if (!(orgs instanceof List<?> list)) return List.of();
        List<OrgRole> result = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?,?> m) {
                String orgId = String.valueOf(m.get("orgId"));
                String role  = String.valueOf(m.get("role"));
                if (orgId != null && role != null) {
                    result.add(new OrgRole(orgId, role));
                }
            }
        }
        return result;
    }

    public long extractVersion(Jws<Claims> jws) {
        Object v = jws.getPayload().get("ver");
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception ignored) { return 1L; }
    }

    // ========= DTOs compartidos =========

    /** Par {orgId, role} para el claim "orgs". */
    public record OrgRole(String orgId, String role) {}

    /** Payload legacy (orgId + roles) usado por servicios antiguos. */
    public record JwtPayload(String userId, String orgId, List<String> roles) {}
}