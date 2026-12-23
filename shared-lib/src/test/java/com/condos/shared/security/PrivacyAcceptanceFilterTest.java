package com.condos.shared.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** S12-06 (S12-REV-02): el servidor exige la versión vigente del aviso de privacidad (claim {@code pv}). */
class PrivacyAcceptanceFilterTest {

    final JwtService jwt = jwt();

    static JwtService jwt() {
        JwtService j = JwtServiceVersionTest.jwt("local", "", "");
        j.setAccountVersionChecker((sub, ver) -> ver >= 2); // ver 1 = sesión revocada
        j.validateSecret();
        return j;
    }

    String token(String role, String pv, long ver) {
        return jwt.generate("u1", "u@x.mx", List.of(new JwtService.OrgRole("o1", role)), ver, pv);
    }

    record Result(int status, String body, boolean passed) {}

    Result run(PrivacyAcceptanceFilter f, String method, String path, String token) throws Exception {
        var req = new MockHttpServletRequest(method, path);
        if (token != null) req.addHeader("Authorization", "Bearer " + token);
        var res = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        f.doFilter(req, res, chain);
        return new Result(res.getStatus(), res.getContentAsString(), chain.getRequest() != null);
    }

    @Test
    void businessApiRejectsTokenWithoutCurrentVersion() throws Exception {
        var f = PrivacyAcceptanceFilter.forBusinessApis(jwt);
        for (String pv : new String[]{null, "2026-01-anterior", ""}) {
            var r = run(f, "GET", "/condos/api/board/boards", token("ADMINISTRADOR", pv, 2));
            assertThat(r.passed()).isFalse();
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.body()).contains("\"code\":\"PRIVACY_NOT_ACCEPTED\"").contains(PrivacyNotice.CURRENT_VERSION);
        }
        assertThat(run(f, "POST", "/condos/api/billing/payments", token("CONDOMINO", null, 2)).status()).isEqualTo(403);
    }

    @Test
    void currentVersionAndSuperadminPass() throws Exception {
        var f = PrivacyAcceptanceFilter.forBusinessApis(jwt);
        assertThat(run(f, "GET", "/condos/api/board/boards", token("ADMINISTRADOR", PrivacyNotice.CURRENT_VERSION, 2)).passed()).isTrue();
        assertThat(run(f, "GET", "/condos/api/tenant", token("SUPERADMIN", null, 2)).passed()).isTrue();
    }

    @Test
    void noTokenInvalidOrRevokedTokenIsLeftToTheChain() throws Exception {
        var f = PrivacyAcceptanceFilter.forBusinessApis(jwt);
        assertThat(run(f, "GET", "/condos/api/board/boards", null).passed()).isTrue();
        assertThat(run(f, "GET", "/condos/api/board/boards", "no-es-un-jwt").passed()).isTrue();
        // sesión revocada (ver viejo): decide la cadena (401), no un 403 del aviso
        assertThat(run(f, "GET", "/condos/api/board/boards", token("ADMINISTRADOR", null, 1)).passed()).isTrue();
    }

    @Test
    void internalHealthAndPreflightAreNotBusiness() throws Exception {
        var f = PrivacyAcceptanceFilter.forBusinessApis(jwt);
        String t = token("ADMINISTRADOR", null, 2);
        for (String p : List.of("/internal/users/names", "/actuator/health", "/health", "/api/health")) {
            assertThat(run(f, "GET", p, t).passed()).as(p).isTrue();
        }
        assertThat(run(f, "OPTIONS", "/condos/api/board/boards", t).passed()).isTrue();
        assertThat(PrivacyAcceptanceFilter.notBusiness("/internalx")).isFalse();
        assertThat(PrivacyAcceptanceFilter.notBusiness("/healthz")).isFalse();
    }

    @Test
    void forPathsOnlyGuardsTheGivenPrefixes() throws Exception {
        var f = PrivacyAcceptanceFilter.forPaths(jwt, "/condos/api/auth/users/");
        String t = token("ADMINISTRADOR", null, 2);
        assertThat(run(f, "PATCH", "/condos/api/auth/users/x/password", t).status()).isEqualTo(403);
        for (String p : List.of("/condos/api/auth/me", "/condos/api/auth/me/privacy-acceptance", "/condos/api/auth/login")) {
            assertThat(run(f, "GET", p, t).passed()).as(p).isTrue();
        }
    }

    @Test
    void reissueKeepsClaimsAndExpirationAndSetsVersion() {
        String old = token("CONDOMINO", null, 2);
        var before = jwt.parse(old).getPayload();
        var after = jwt.parse(jwt.reissueWithPrivacy(before, PrivacyNotice.CURRENT_VERSION)).getPayload();
        assertThat(after.getSubject()).isEqualTo("u1");
        assertThat(after.get("email")).isEqualTo("u@x.mx");
        assertThat(after.get("orgs")).isEqualTo(before.get("orgs"));
        assertThat(jwt.extractVersion(jwt.parse(jwt.reissueWithPrivacy(before, "x")))).isEqualTo(2L);
        assertThat(after.getExpiration()).isEqualTo(before.getExpiration());
        assertThat(after.get(PrivacyNotice.CLAIM)).isEqualTo(PrivacyNotice.CURRENT_VERSION);
        assertThat(PrivacyNotice.isSatisfied(after)).isTrue();
        assertThat(PrivacyNotice.isSatisfied(before)).isFalse();
    }

    @Test
    void requiredRule() {
        assertThat(PrivacyNotice.isRequired(false, null)).isTrue();
        assertThat(PrivacyNotice.isRequired(false, "vieja")).isTrue();
        assertThat(PrivacyNotice.isRequired(false, PrivacyNotice.CURRENT_VERSION)).isFalse();
        assertThat(PrivacyNotice.isRequired(true, null)).isFalse();
    }
}
