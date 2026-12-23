package com.condos.auth.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S2-02 / A5 (QA-S2-02e/j): con el SecurityConfig REAL de auth-api, los internos en /internal/auth/**
 * exigen X-Internal-Secret (antes se comparaba con equals y vivían bajo el prefijo público).
 */
@SpringJUnitWebConfig(InternalEndpointsSecurityTest.Cfg.class)
@TestPropertySource(properties = {
        "internal.auth-user.secret=" + InternalEndpointsSecurityTest.INTERNAL,
        "internal.auth-tenant.secret=" + InternalEndpointsSecurityTest.TENANT,
        "internal.auth-board.secret=" + InternalEndpointsSecurityTest.BOARD,
        "internal.auth-billing.secret=" + InternalEndpointsSecurityTest.BILLING,
        // S12-06: JwtService para el filtro del aviso de privacidad (relleno de baja entropía; ver apagado en esta prueba)
        "app.security.jwt.secret=jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj", "app.security.jwt.issuer=test",
        "app.security.jwt.expires-minutes=5", "app.security.account-version.mode=off"})
class InternalEndpointsSecurityTest {

    static final String INTERNAL = "internal-test-secret-0123456789";
    // S4-02: relleno de baja entropía, uno por par
    static final String TENANT = "nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn";
    static final String BOARD = "oooooooooooooooooooooooooooooooo";
    static final String BILLING = "iiiiiiiiiiiiiiiiiiiiiiiiiiiiiiii";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, Probe.class, com.condos.shared.security.JwtService.class})
    static class Cfg {}

    @RestController
    static class Probe {
        @GetMapping("/internal/auth/accounts/by-email")
        String byEmail() { return "ok"; }

        @GetMapping("/internal/accounts/{sub}/version")
        String version() { return "{\"version\":1}"; }

        @org.springframework.web.bind.annotation.PostMapping("/internal/auth/accounts/{id}/revoke-sessions")
        String revoke() { return "{\"version\":2}"; }

        @GetMapping("/condos/api/auth/internal/accounts/by-email")
        String legacy() { return "legacy"; }

        @org.springframework.web.bind.annotation.PatchMapping("/condos/api/auth/users/{id}/password")
        String adminPassword() { return "ok"; }

        @GetMapping("/condos/api/auth/me")
        String me() { return "me"; }

        @GetMapping("/condos/api/auth/ping")
        String ping() { return "pong"; }

        @GetMapping("/v3/api-docs")
        String docs() { return "docs"; }

        @org.springframework.web.bind.annotation.PostMapping({"/condos/api/auth/password/forgot", "/condos/api/auth/password/token/check",
                "/condos/api/auth/password/reset", "/condos/api/auth/password/invite/accept", "/condos/api/auth/password/otro"})
        String publicPassword() { return "ok"; }

        @org.springframework.web.bind.annotation.PostMapping("/internal/auth/accounts/{id}/invite")
        String invite() { return "{\"sent\":true}"; }
    }

    /** S12-02/03: los 4 endpoints de contraseña son públicos; cualquier otro bajo /password no; invitar es interno. */
    @Test
    void passwordEndpointsArePublicAndInviteIsInternal() throws Exception {
        for (String p : new String[]{"forgot", "token/check", "reset", "invite/accept"}) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/condos/api/auth/password/" + p))
                    .andExpect(status().isOk());
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/condos/api/auth/password/otro"))
                .andExpect(status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/auth/accounts/x/invite"))
                .andExpect(status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/auth/accounts/x/invite")
                        .header("X-Internal-Secret", INTERNAL))
                .andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/auth/accounts/x/invite")
                        .header("X-Internal-Secret", BOARD))
                .andExpect(status().isForbidden());
    }

    @Autowired WebApplicationContext wac;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac)
                .addFilters(new DelegatingFilterProxy("springSecurityFilterChain", wac))
                .build();
    }

    @Test
    void missingHeaderIs401() throws Exception {
        mvc.perform(get("/internal/auth/accounts/by-email")).andExpect(status().isUnauthorized());
    }

    @Test
    void wrongHeaderIs401() throws Exception {
        mvc.perform(get("/internal/auth/accounts/by-email").header("X-Internal-Secret", "change-me"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void correctHeaderPasses() throws Exception {
        mvc.perform(get("/internal/auth/accounts/by-email").header("X-Internal-Secret", INTERNAL))
                .andExpect(status().isOk());
    }

    @Test
    void internalUnderPublicPrefixIsDeniedEvenWithSecret() throws Exception {
        mvc.perform(get("/condos/api/auth/internal/accounts/by-email").header("X-Internal-Secret", INTERNAL))
                .andExpect(status().is4xxClientError()); // anónimo + denyAll → 401 (nunca llega al controller)
    }

    @Test
    void publicEndpointsUnchanged() throws Exception {
        mvc.perform(get("/condos/api/auth/ping")).andExpect(status().isOk());
    }

    @Test
    void swaggerOpenOutsideProd() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()); // springdoc activo por defecto (dev)
    }

    /** S4-02: cada par consulta la versión con SU secreto; solo user-api usa el resto de /internal/**. */
    @Test
    void versionEndpointIsOpenToEveryPeerButOtherInternalsOnlyToUserApi() throws Exception {
        for (String peer : new String[]{INTERNAL, TENANT, BOARD, BILLING}) {
            mvc.perform(get("/internal/accounts/u1/version").header("X-Internal-Secret", peer))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/internal/accounts/u1/version")).andExpect(status().isUnauthorized());
        for (String peer : new String[]{TENANT, BOARD, BILLING}) {
            mvc.perform(get("/internal/auth/accounts/by-email").header("X-Internal-Secret", peer))
                    .andExpect(status().isForbidden());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post("/internal/auth/accounts/u1/revoke-sessions").header("X-Internal-Secret", peer))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/internal/auth/accounts/u1/revoke-sessions").header("X-Internal-Secret", INTERNAL))
                .andExpect(status().isOk());
    }

    @Test
    void missingPeerSecretFailsAtStartup() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new SecurityConfig().api(null, INTERNAL, TENANT, "", BILLING, true, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("INTERNAL_AUTH_BOARD_SECRET");
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.condos.shared.security.JwtService jwt;

    /** S12-06 (S12-REV-02): en auth-api, administrar cuentas exige el aviso vigente; /me no. */
    @Test
    void privacyNoticeRequiredForAccountAdministrationOnly() throws Exception {
        var orgs = java.util.List.of(new com.condos.shared.security.JwtService.OrgRole("o1", "ADMINISTRADOR"));
        String without = "Bearer " + jwt.generate("u1", "u@x.mx", orgs, 1L);
        String with = "Bearer " + jwt.generate("u1", "u@x.mx", orgs, 1L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/condos/api/auth/users/u2/password").header("Authorization", without))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("PRIVACY_NOT_ACCEPTED"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/condos/api/auth/users/u2/password").header("Authorization", with))
                .andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/condos/api/auth/me").header("Authorization", without))
                .andExpect(status().isOk());
    }
}
