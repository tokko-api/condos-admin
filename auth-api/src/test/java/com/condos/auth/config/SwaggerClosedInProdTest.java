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

/** S2-11 (S2-SEC-04): con springdoc apagado (perfil prod) Swagger/OpenAPI quedan denegados en Spring. */
@SpringJUnitWebConfig(SwaggerClosedInProdTest.Cfg.class)
@TestPropertySource(properties = {
        "internal.auth-user.secret=" + InternalEndpointsSecurityTest.INTERNAL,
        "internal.auth-tenant.secret=" + InternalEndpointsSecurityTest.TENANT,
        "internal.auth-board.secret=" + InternalEndpointsSecurityTest.BOARD,
        "internal.auth-billing.secret=" + InternalEndpointsSecurityTest.BILLING,
        "springdoc.api-docs.enabled=false",
        "app.security.jwt.secret=jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj", "app.security.jwt.issuer=test",
        "app.security.jwt.expires-minutes=5", "app.security.account-version.mode=off"})
class SwaggerClosedInProdTest {

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, Probe.class, com.condos.shared.security.JwtService.class})
    static class Cfg {}

    @RestController
    static class Probe {
        @GetMapping("/v3/api-docs")
        String docs() { return "docs"; }

        @GetMapping("/swagger-ui/index.html")
        String ui() { return "ui"; }

        @GetMapping("/actuator/health")
        String health() { return "UP"; }
    }

    @Autowired WebApplicationContext wac;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac)
                .addFilters(new DelegatingFilterProxy("springSecurityFilterChain", wac)).build();
    }

    @Test
    void swaggerDenied() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().is4xxClientError());
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().is4xxClientError());
    }

    @Test
    void healthStillOpen() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }
}
