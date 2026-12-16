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
@TestPropertySource(properties = "internal.auth-user.secret=" + InternalEndpointsSecurityTest.INTERNAL)
class InternalEndpointsSecurityTest {

    static final String INTERNAL = "internal-test-secret-0123456789";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, Probe.class})
    static class Cfg {}

    @RestController
    static class Probe {
        @GetMapping("/internal/auth/accounts/by-email")
        String byEmail() { return "ok"; }

        @GetMapping("/condos/api/auth/internal/accounts/by-email")
        String legacy() { return "legacy"; }

        @GetMapping("/condos/api/auth/ping")
        String ping() { return "pong"; }

        @GetMapping("/v3/api-docs")
        String docs() { return "docs"; }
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
}
