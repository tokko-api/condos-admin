package com.condos.shared.security;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S4-02: {@link JwtService#parse} rechaza un token auténtico cuyo {@code ver} quedó atrás. */
class JwtServiceVersionTest {

    static final String SECRET = "t".repeat(48);

    static JwtService jwt(String mode, String url, String versionSecret) {
        JwtService j = new JwtService();
        ReflectionTestUtils.setField(j, "secret", SECRET);
        ReflectionTestUtils.setField(j, "issuer", "condos-test");
        ReflectionTestUtils.setField(j, "expMin", 5L);
        ReflectionTestUtils.setField(j, "versionMode", mode);
        ReflectionTestUtils.setField(j, "authApiInternalUrl", url);
        ReflectionTestUtils.setField(j, "versionSecret", versionSecret);
        ReflectionTestUtils.setField(j, "versionCacheSeconds", 30L);
        return j;
    }

    @Test
    void staleVersionIsRevoked_currentPasses() {
        JwtService j = jwt("local", "", "");
        j.setAccountVersionChecker((sub, ver) -> "u1".equals(sub) && ver >= 2);
        j.validateSecret();
        String old = j.generate("u1", "u@x.mx", List.of(new JwtService.OrgRole("o1", "CONDOMINO")), 1L);
        String fresh = j.generate("u1", "u@x.mx", List.of(new JwtService.OrgRole("o1", "CONDOMINO")), 2L);
        assertThatThrownBy(() -> j.parse(old)).isInstanceOf(RevokedTokenException.class)
                .isInstanceOf(io.jsonwebtoken.JwtException.class);
        assertThat(j.parse(fresh).getPayload().getSubject()).isEqualTo("u1");
    }

    @Test
    void remoteModeRequiresUrlAndPeerSecret() {
        assertThatThrownBy(() -> jwt("remote", "", "s".repeat(32)).validateSecret())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("AUTH_API_INTERNAL_URL");
        assertThatThrownBy(() -> jwt("remote", "http://auth-api:8080", "corto").validateSecret())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("INTERNAL_AUTH_")
                .hasMessageNotContaining("corto");
        JwtService ok = jwt("remote", "http://auth-api:8080", "s".repeat(32));
        ok.validateSecret();
        assertThat(ReflectionTestUtils.getField(ok, "versionChecker")).isInstanceOf(RemoteAccountVersionChecker.class);
    }

    @Test
    void remoteModeFailsClosedWhenAuthApiIsUnreachable() {
        JwtService j = jwt("remote", "http://127.0.0.1:9", "s".repeat(32));
        j.validateSecret();
        String token = j.generate("u1", "u@x.mx", List.of(), 1L);
        assertThatThrownBy(() -> j.parse(token)).isInstanceOf(RevokedTokenException.class);
    }

    @Test
    void localModeWithoutCheckerAndUnknownModeFailAtStartup() {
        assertThatThrownBy(() -> jwt("local", "", "").validateSecret()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> jwt("whatever", "", "").validateSecret()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void offModeSkipsTheCheck() {
        JwtService j = jwt("off", "", "");
        j.setAccountVersionChecker((sub, ver) -> false);
        j.validateSecret();
        assertThat(j.parse(j.generate("u1", "u@x.mx", List.of(), 1L)).getPayload().getSubject()).isEqualTo("u1");
    }

    /** S11-02 (ARQ-35): un token firmado con la llave correcta pero sin {@code ver} (formato legado) se rechaza. */
    @Test
    void tokenWithoutVerIsRejectedEvenWithTheCheckOff() {
        JwtService j = jwt("off", "", "");
        j.validateSecret();
        var key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String legacy = io.jsonwebtoken.Jwts.builder().issuer("condos-test").subject("u1")
                .claim("orgId", "o1").claim("roles", List.of("ADMINISTRADOR"))
                .expiration(new java.util.Date(System.currentTimeMillis() + 60_000)).signWith(key).compact();
        String textVer = io.jsonwebtoken.Jwts.builder().issuer("condos-test").subject("u1").claim("ver", "1")
                .expiration(new java.util.Date(System.currentTimeMillis() + 60_000)).signWith(key).compact();
        assertThatThrownBy(() -> j.parse(legacy)).isInstanceOf(io.jsonwebtoken.MalformedJwtException.class);
        assertThatThrownBy(() -> j.parse(textVer)).isInstanceOf(io.jsonwebtoken.JwtException.class);
        assertThat(j.parse(j.generate("u1", "u@x.mx", List.of(), 1L)).getPayload().getSubject()).isEqualTo("u1");
    }
}
