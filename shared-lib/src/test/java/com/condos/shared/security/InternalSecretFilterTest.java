package com.condos.shared.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S2-02 / QA-S2-02e / QA-S2-02j: comparador de X-Internal-Secret y fail-fast del secreto. */
class InternalSecretFilterTest {

    static final String SECRET = "t".repeat(32); // 32 bytes de relleno, solo para test (sin entropía: no dispara gitleaks)

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    private MockHttpServletResponse call(String path, String header) throws Exception {
        var f = InternalSecretFilter.of("INTERNAL_TEST_SECRET", SECRET);
        var req = new MockHttpServletRequest("GET", path);
        if (header != null) req.addHeader(InternalSecretFilter.HEADER, header);
        var res = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        f.doFilter(req, res, chain);
        if (chain.getRequest() != null) res.setStatus(200); // llegó al "controller"
        return res;
    }

    @Test
    void correctSecretPassesAndSetsInternalAuthority() throws Exception {
        var f = InternalSecretFilter.of("INTERNAL_TEST_SECRET", SECRET);
        var req = new MockHttpServletRequest("GET", "/internal/users/x/assignments");
        req.addHeader(InternalSecretFilter.HEADER, SECRET);
        var chain = new MockFilterChain();
        f.doFilter(req, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .extracting(Object::toString).containsExactly(InternalSecretFilter.AUTHORITY);
    }

    @Test
    void missingEmptyBlankWrongAndSameLengthWrongAreAll401WithSameBody() throws Exception {
        String sameLength = "X" + SECRET.substring(1);
        String[] bad = {null, "", " ", "  " + SECRET + "  ", "nope", sameLength, SECRET + "x"};
        String firstBody = null;
        for (String h : bad) {
            var res = call("/internal/users/x", h);
            assertThat(res.getStatus()).as("header=%s", h == null ? "<ausente>" : "<valor>").isEqualTo(401);
            if (firstBody == null) firstBody = res.getContentAsString();
            assertThat(res.getContentAsString()).isEqualTo(firstBody);
            assertThat(res.getContentAsString()).doesNotContain(SECRET);
        }
    }

    @Test
    void nonInternalPathsAreNotFiltered() throws Exception {
        assertThat(call("/condos/api/user/me", null).getStatus()).isEqualTo(200);
        assertThat(call("/internalx", null).getStatus()).isEqualTo(200);
        assertThat(call("/internal", null).getStatus()).isEqualTo(401);
        assertThat(call("/internal/boards/1/units", null).getStatus()).isEqualTo(401);
    }

    @Test
    void missingOrShortSecretFailsAtStartupWithoutLeakingValue() {
        assertThatThrownBy(() -> InternalSecretFilter.of("INTERNAL_TEST_SECRET", null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("INTERNAL_TEST_SECRET");
        assertThatThrownBy(() -> InternalSecretFilter.of("INTERNAL_TEST_SECRET", "  "))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> InternalSecretFilter.of("INTERNAL_TEST_SECRET", "short-secret-123"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("short-secret-123");
    }

    @Test
    void jwtSecretMustHave32Bytes() {
        var j = new JwtService();
        org.springframework.test.util.ReflectionTestUtils.setField(j, "secret", "too-short");
        assertThatThrownBy(j::validateSecret).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET").hasMessageNotContaining("too-short");
        org.springframework.test.util.ReflectionTestUtils.setField(j, "secret", SECRET);
        // S4-02: sin URL de auth-api el modo remote (por defecto) no arranca; aquí solo se prueba JWT_SECRET.
        org.springframework.test.util.ReflectionTestUtils.setField(j, "versionMode", "off");
        j.validateSecret();
    }

    /** S4-02: varios pares; cada secreto da INTERNAL_SERVICE + su autoridad de par, y un secreto ajeno da 401. */
    @Test
    void peersGetTheirOwnAuthority() throws Exception {
        String a = "a".repeat(32), b = "b".repeat(32);
        var f = InternalSecretFilter.ofPeers(java.util.Map.of("INTERNAL_A_SECRET", a, "INTERNAL_B_SECRET", b));
        for (String[] c : new String[][]{{a, "INTERNAL_A_SECRET"}, {b, "INTERNAL_B_SECRET"}}) {
            SecurityContextHolder.clearContext();
            var req = new MockHttpServletRequest("GET", "/internal/accounts/u1/version");
            req.addHeader(InternalSecretFilter.HEADER, c[0]);
            var chain = new MockFilterChain();
            f.doFilter(req, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).isNotNull();
            assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                    .extracting(Object::toString)
                    .containsExactlyInAnyOrder(InternalSecretFilter.AUTHORITY, InternalSecretFilter.peerAuthority(c[1]));
        }
        var req = new MockHttpServletRequest("GET", "/internal/accounts/u1/version");
        req.addHeader(InternalSecretFilter.HEADER, "c".repeat(32));
        var res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(401);
        assertThatThrownBy(() -> InternalSecretFilter.ofPeers(java.util.Map.of("INTERNAL_A_SECRET", a, "INTERNAL_C_SECRET", "corto")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("INTERNAL_C_SECRET");
    }
}
