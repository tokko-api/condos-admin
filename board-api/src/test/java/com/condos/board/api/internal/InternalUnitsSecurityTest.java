package com.condos.board.api.internal;

import com.condos.board.config.JwtAuthFilter;
import com.condos.board.config.SecurityConfig;
import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.UnitRepository;
import com.condos.shared.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** S2-06 / QA-S2-06b/n: endpoint interno de unidades con el SecurityConfig REAL de board-api. */
@SpringJUnitWebConfig(InternalUnitsSecurityTest.Cfg.class)
@TestPropertySource(properties = {"internal.board.secret=" + InternalUnitsSecurityTest.SECRET,
        "app.security.jwt.secret=test-secret-test-secret-test-secret-123456",
        "app.security.jwt.issuer=condos-test", "app.security.jwt.expires-minutes=5"})
class InternalUnitsSecurityTest {

    static final String SECRET = "board-internal-test-secret-0123";
    static final String BOARD = "cccccccccccccccccccccccc";
    static final String ORG = "aaaaaaaaaaaaaaaaaaaaaaaa";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, InternalUnitsController.class})
    static class Cfg {
        @Bean JwtService jwtService() { return new JwtService(); }
        /** S4-02: doble del verificador de ver (la versión vigente de todas las cuentas es 2). */
        @Bean com.condos.shared.security.AccountVersionChecker accountVersionChecker() { return (sub, ver) -> ver >= 2; }
        @Bean JwtAuthFilter jwtAuthFilter(JwtService j) { return new JwtAuthFilter(j); }
        @Bean BoardRepository boardRepository() { return mock(BoardRepository.class); }
        @Bean UnitRepository unitRepository() { return mock(UnitRepository.class); }
    }

    @Autowired WebApplicationContext wac;
    @Autowired BoardRepository boards;
    @Autowired UnitRepository units;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        Board b = new Board();
        b.id = BOARD;
        b.orgId = ORG;
        when(boards.findById(BOARD)).thenReturn(Optional.of(b));
        Unit u = Unit.newUnit(ORG, BOARD, "Casa 1", "Juan Pérez", "resident-1", BigDecimal.ONE);
        u.setId("111111111111111111111111");
        when(units.findByBoardId(eq(BOARD), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(u)));
    }

    @Test
    void withoutOrWrongHeaderIs401() throws Exception {
        mvc.perform(get("/internal/boards/" + BOARD + "/units")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/boards/" + BOARD + "/units").header("X-Internal-Secret", "x" + SECRET.substring(1)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void correctHeaderReturnsOnlyIdAndActive() throws Exception {
        mvc.perform(get("/internal/boards/" + BOARD + "/units").header("X-Internal-Secret", SECRET))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orgId").value(ORG))
                .andExpect(jsonPath("$.units[0].id").value("111111111111111111111111"))
                .andExpect(jsonPath("$.units[0].active").value(true))
                .andExpect(content().string(not(containsString("resident-1"))))
                .andExpect(content().string(not(containsString("Juan"))))
                .andExpect(content().string(not(containsString("Casa 1"))));
    }

    @Test
    void invalidBoardIdIs400() throws Exception {
        mvc.perform(get("/internal/boards/not-an-id/units").header("X-Internal-Secret", SECRET))
                .andExpect(status().isBadRequest());
    }

    /** S2-11 (S2-SEC-04): /actuator/** (salvo health) ya no es permitAll. */
    @Test
    void actuatorOtherThanHealthRequiresAuth() throws Exception {
        mvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().is(org.hamcrest.Matchers.not(401)));
    }

    /** S4-02 (SEC-12): con el SecurityConfig real, un token con ver anterior al vigente → 401 (vigente → pasa). */
    @Test
    void staleAccountVersionIs401() throws Exception {
        JwtService j = wac.getBean(JwtService.class);
        var orgs = List.of(new JwtService.OrgRole(ORG, "ADMINISTRADOR"));
        // Ruta sin controller: autenticado → 404; anónimo → 401.
        mvc.perform(get("/condos/api/board/s4-02-probe").header("Authorization", "Bearer " + j.generate("u1", "u@x.mx", orgs, 2L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION)))
                .andExpect(status().isNotFound());
        mvc.perform(get("/condos/api/board/s4-02-probe").header("Authorization", "Bearer " + j.generate("u1", "u@x.mx", orgs, 1L)))
                .andExpect(status().isUnauthorized());
        // S12-06 (S12-REV-02): vigente pero sin aceptar el aviso de privacidad vigente → 403 PRIVACY_NOT_ACCEPTED
        mvc.perform(get("/condos/api/board/s4-02-probe").header("Authorization", "Bearer " + j.generate("u1", "u@x.mx", orgs, 2L)))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("PRIVACY_NOT_ACCEPTED"));
    }
}
