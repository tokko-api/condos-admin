package com.condos.user.config;

import com.condos.shared.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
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

/**
 * S1-16 / S1-SEC-15: con el SecurityConfig REAL de user-api, un token
 * ausente, inválido o expirado responde 401 (antes 403), igual que board y billing.
 */
@SpringJUnitWebConfig(SecurityEntryPointTest.Cfg.class)
@org.springframework.test.context.TestPropertySource(properties = {
        "app.security.jwt.secret=" + SecurityEntryPointTest.SECRET,
        "app.security.jwt.issuer=condos-test",
        "app.security.jwt.expires-minutes=5",
        "internal.auth-user.secret=" + SecurityEntryPointTest.INTERNAL,
        "internal.user-board.secret=" + SecurityEntryPointTest.BOARD_INTERNAL})
class SecurityEntryPointTest {

    static final String SECRET = "test-secret-test-secret-test-secret-123456";
    static final String INTERNAL = "internal-test-secret-0123456789";
    static final String BOARD_INTERNAL = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"; // S8 (BE-8.7): par board-api -> user-api

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, SecurityEntryPointTest.Probe.class})
    static class Cfg {
        /** S4-02: doble del verificador de ver (la versión vigente de todas las cuentas es 1). */
        @Bean
        com.condos.shared.security.AccountVersionChecker accountVersionChecker() {
            return (sub, ver) -> ver >= 1;
        }

        @Bean
        JwtService jwtService() {
            return jwt(5L);
        }
    }

    @RestController
    static class Probe {
        @GetMapping("/condos/api/probe")
        String probe() { return "ok"; }

        @GetMapping("/internal/users/probe")
        String internal() { return "internal"; }

        @GetMapping("/internal/users/names")
        String names() { return "names"; }

        @GetMapping("/internal/users/condominos")
        String condominos() { return "condominos"; }

        @GetMapping("/condos/api/user/internal/users/probe")
        String legacyInternal() { return "legacy"; }
    }

    static JwtService jwt(long expMinutes) {
        JwtService j = new JwtService();
        ReflectionTestUtils.setField(j, "secret", SECRET);
        ReflectionTestUtils.setField(j, "issuer", "condos-test");
        ReflectionTestUtils.setField(j, "expMin", expMinutes);
        return j;
    }

    @Autowired WebApplicationContext wac;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
    }

    private static String token(long expMinutes) {
        return jwt(expMinutes).generate("u1", "u@x.mx",
                List.of(new JwtService.OrgRole("aaaaaaaaaaaaaaaaaaaaaaaa", "ADMINISTRADOR")), 1L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
    }

    @Test
    void missingTokenIs401() throws Exception {
        mvc.perform(get("/condos/api/probe")).andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenIs401() throws Exception {
        mvc.perform(get("/condos/api/probe").header("Authorization", "Bearer " + token(-5L)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void invalidTokenIs401() throws Exception {
        mvc.perform(get("/condos/api/probe").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized());
    }

    /** S4-02 (SEC-12): token auténtico con ver anterior al accountVersion vigente → 401. */
    @Test
    void staleAccountVersionIs401() throws Exception {
        String stale = jwt(5L).generate("u1", "u@x.mx",
                List.of(new JwtService.OrgRole("aaaaaaaaaaaaaaaaaaaaaaaa", "ADMINISTRADOR")), 0L);
        mvc.perform(get("/condos/api/probe").header("Authorization", "Bearer " + stale))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validTokenPasses() throws Exception {
        mvc.perform(get("/condos/api/probe").header("Authorization", "Bearer " + token(5L)))
                .andExpect(status().isOk());
    }

    // ===== S2-02 / A5 / SEC-07: internos con X-Internal-Secret =====

    @Test
    void internalWithoutHeaderIs401() throws Exception {
        mvc.perform(get("/internal/users/probe")).andExpect(status().isUnauthorized());
    }

    @Test
    void internalWithWrongHeaderIs401EvenWithValidJwt() throws Exception {
        mvc.perform(get("/internal/users/probe").header("X-Internal-Secret", "x" + INTERNAL.substring(1))
                        .header("Authorization", "Bearer " + token(5L)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void internalWithCorrectHeaderPasses() throws Exception {
        mvc.perform(get("/internal/users/probe").header("X-Internal-Secret", INTERNAL))
                .andExpect(status().isOk());
    }

    @Test
    void internalUnderPublicPrefixIsDeniedEvenWithJwt() throws Exception {
        mvc.perform(get("/condos/api/user/internal/users/probe").header("Authorization", "Bearer " + token(5L)))
                .andExpect(status().isForbidden());
    }

    /** S8 (BE-8.7): el secreto de board-api solo abre GET /internal/users/names; el de auth-api no lo abre. */
    @Test
    void boardPeerOnlyReachesNames() throws Exception {
        mvc.perform(get("/internal/users/names").header("X-Internal-Secret", BOARD_INTERNAL)).andExpect(status().isOk());
        mvc.perform(get("/internal/users/probe").header("X-Internal-Secret", BOARD_INTERNAL)).andExpect(status().isForbidden());
        mvc.perform(get("/internal/users/names").header("X-Internal-Secret", INTERNAL)).andExpect(status().isForbidden());
        mvc.perform(get("/internal/users/names")).andExpect(status().isUnauthorized());
    }

    /** S10-03 (ARQ-68): el par board-api también abre GET /internal/users/condominos; el de auth-api no. */
    @Test
    void boardPeerReachesCondominos() throws Exception {
        mvc.perform(get("/internal/users/condominos").header("X-Internal-Secret", BOARD_INTERNAL)).andExpect(status().isOk());
        mvc.perform(get("/internal/users/condominos").header("X-Internal-Secret", INTERNAL)).andExpect(status().isForbidden());
        mvc.perform(get("/internal/users/condominos")).andExpect(status().isUnauthorized());
    }

    /** S12-06 (S12-REV-02): sin la versión vigente del aviso en el token → 403 PRIVACY_NOT_ACCEPTED; SUPERADMIN exento. */
    @Test
    void tokenWithoutCurrentPrivacyVersionIs403() throws Exception {
        String noPv = jwt(5L).generate("u1", "u@x.mx", List.of(new JwtService.OrgRole("aaaaaaaaaaaaaaaaaaaaaaaa", "ADMINISTRADOR")), 1L);
        mvc.perform(get("/condos/api/probe").header("Authorization", "Bearer " + noPv))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("PRIVACY_NOT_ACCEPTED"));
        String root = jwt(5L).generate("root", "r@x.mx", List.of(new JwtService.OrgRole("000000000000000000000000", "SUPERADMIN")), 1L);
        mvc.perform(get("/condos/api/probe").header("Authorization", "Bearer " + root)).andExpect(status().isOk());
    }
}
