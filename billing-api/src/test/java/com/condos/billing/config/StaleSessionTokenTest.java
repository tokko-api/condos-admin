package com.condos.billing.config;

import com.condos.shared.security.AccountVersionChecker;
import com.condos.shared.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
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
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** S4-02 (SEC-12): con el SecurityConfig y el JwtAuthFilter REALES de billing, un token con ver viejo → 401. */
@SpringJUnitWebConfig(StaleSessionTokenTest.Cfg.class)
@TestPropertySource(properties = {
        "app.security.jwt.secret=test-secret-test-secret-test-secret-123456",
        "app.security.jwt.issuer=condos-test",
        "app.security.jwt.expires-minutes=5",
        "internal.billing-board.secret=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
class StaleSessionTokenTest {

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, JwtAuthFilter.class, Probe.class})
    static class Cfg {
        @Bean JwtService jwtService() { return new JwtService(); }
        /** Doble del verificador: la versión vigente de todas las cuentas es 2. */
        @Bean AccountVersionChecker accountVersionChecker() { return (sub, ver) -> ver >= 2; }
    }

    @RestController
    static class Probe {
        @GetMapping("/condos/api/billing/s4-02-probe")
        String probe() { return "ok"; }
    }

    @Autowired WebApplicationContext wac;
    @Autowired JwtService jwt;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
    }

    private String token(long ver) {
        return jwt.generate("u1", "u@x.mx", List.of(new JwtService.OrgRole("aaaaaaaaaaaaaaaaaaaaaaaa", "ADMINISTRADOR")), ver, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
    }

    @Test
    void currentVersionPasses() throws Exception {
        mvc.perform(get("/condos/api/billing/s4-02-probe").header("Authorization", "Bearer " + token(2L)))
                .andExpect(status().isOk());
    }

    @Test
    void staleVersionIs401() throws Exception {
        mvc.perform(get("/condos/api/billing/s4-02-probe").header("Authorization", "Bearer " + token(1L)))
                .andExpect(status().isUnauthorized());
    }

    /** S12-06 (S12-REV-02): con el SecurityConfig real, sin la versión vigente del aviso → 403 PRIVACY_NOT_ACCEPTED. */
    @Test
    void withoutCurrentPrivacyVersionIs403() throws Exception {
        var orgs = List.of(new JwtService.OrgRole("aaaaaaaaaaaaaaaaaaaaaaaa", "ADMINISTRADOR"));
        mvc.perform(get("/condos/api/billing/s4-02-probe").header("Authorization", "Bearer " + jwt.generate("u1", "u@x.mx", orgs, 2L, "2026-01-anterior")))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("PRIVACY_NOT_ACCEPTED"));
        mvc.perform(get("/condos/api/billing/s4-02-probe").header("Authorization", "Bearer " + jwt.generate("u1", "u@x.mx", orgs, 2L)))
                .andExpect(status().isForbidden());
    }
}
