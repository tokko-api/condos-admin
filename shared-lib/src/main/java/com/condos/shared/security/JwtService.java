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
 * - S11-02 (ARQ-35): sin formato legado (orgId + roles): ni se emite ni se acepta un token sin {@code ver}.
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
        return generate(userId, email, activeOrgs, version, null);
    }

    /**
     * S12-06 (S12-REV-02): igual, con la versión del aviso de privacidad aceptada por la cuenta en el claim
     * {@value PrivacyNotice#CLAIM} ({@code null} = nunca lo aceptó: sin claim).
     */
    public String generate(String userId, String email, List<OrgRole> activeOrgs, long version, String privacyVersion) {
        var now = new Date();
        var expiry = Date.from(Instant.now().plus(Duration.ofMinutes(expMin)));

        Map<String, Object> claims = new HashMap<>();
        claims.put("email", email);
        claims.put("orgs", activeOrgs == null ? List.of() :
                activeOrgs.stream().map(o -> Map.of("orgId", o.orgId(), "role", o.role())).toList());
        claims.put("ver", version);
        if (privacyVersion != null) claims.put(PrivacyNotice.CLAIM, privacyVersion);

        return Jwts.builder()
                .issuer(issuer)
                .subject(userId)
                .claims(claims)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(key(), Jwts.SIG.HS256)
                .compact();
    }

    /**
     * S12-06: token renovado tras aceptar el aviso: mismos claims ({@code sub}, {@code email}, {@code orgs},
     * {@code ver}) y el MISMO vencimiento que {@code current} (aceptar no alarga la sesión), con
     * {@value PrivacyNotice#CLAIM} = {@code privacyVersion}. {@code current} debe venir de {@link #parse(String)}.
     */
    public String reissueWithPrivacy(Claims current, String privacyVersion) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("email", current.get("email"));
        claims.put("orgs", current.get("orgs") == null ? List.of() : current.get("orgs"));
        claims.put("ver", current.get("ver"));
        claims.put(PrivacyNotice.CLAIM, privacyVersion);
        return Jwts.builder()
                .issuer(issuer)
                .subject(current.getSubject())
                .claims(claims)
                .issuedAt(new Date())
                .expiration(current.getExpiration())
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
        // S11-02 (ARQ-35): un token sin `ver` (formato legado) se rechaza siempre, también con la verificación apagada.
        long ver = extractVersion(jws);
        if (versionChecker != null && !versionChecker.isCurrent(jws.getPayload().getSubject(), ver)) {
            throw new RevokedTokenException("La sesión fue revocada");
        }
        return jws;
    }

    private SecretKey key() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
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

    /** S11-02 (ARQ-35): sin {@code ver} entero → token inválido (antes valía 1 y un token legado seguía sirviendo). */
    public long extractVersion(Jws<Claims> jws) {
        Object v = jws.getPayload().get("ver");
        if (v instanceof Integer || v instanceof Long) return ((Number) v).longValue();
        throw new MalformedJwtException("token sin claim 'ver'");
    }

    // ========= DTOs compartidos =========

    /** Par {orgId, role} para el claim "orgs". */
    public record OrgRole(String orgId, String role) {}
}