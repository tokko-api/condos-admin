package com.condos.billing.api;

import com.condos.billing.api.dto.AccountStatementResponse;
import com.condos.billing.api.dto.PaymentResponse;
import com.condos.billing.config.JwtAuthFilter;
import com.condos.billing.config.SecurityConfig;
import com.condos.billing.model.PaymentMethod;
import com.condos.billing.model.ReconciliationStatus;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.security.JwtAuth;
import com.condos.billing.service.AccountStatementService;
import com.condos.billing.service.BoardApiClient;
import com.condos.shared.security.AccountVersionChecker;
import com.condos.shared.security.JwtService;
import com.condos.shared.web.GlobalExceptionHandler;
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
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S6-02 (ARQ-40): el JSON del estado de cuenta que recibe el condómino no trae {@code reconciledBy} ni
 * {@code rejectedBy} (sub del staff) y sí {@code rejectionReason} en el pago REJECTED; el staff sigue viendo todo.
 * SecurityConfig, JwtAuthFilter y JwtAuth REALES.
 */
@SpringJUnitWebConfig(AccountStatementPrivacyWebTest.Cfg.class)
@TestPropertySource(properties = {
        "app.security.jwt.secret=test-secret-test-secret-test-secret-123456",
        "app.security.jwt.issuer=condos-test",
        "app.security.jwt.expires-minutes=5",
        "internal.billing-board.secret=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
class AccountStatementPrivacyWebTest {

    static final String ORG = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String UNIT = "cccccccccccccccccccccccc";
    static final String URL = "/condos/api/billing/account-statement";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, JwtAuthFilter.class, AccountStatementController.class, GlobalExceptionHandler.class})
    static class Cfg {
        @Bean JwtService jwtService() { return new JwtService(); }
        @Bean AccountVersionChecker accountVersionChecker() { return (sub, ver) -> true; }
        @Bean AccountStatementService accountStatementService() { return mock(AccountStatementService.class); }
        @Bean BoardApiClient boardApiClient() { return mock(BoardApiClient.class); }

        @Bean
        JwtAuth jwtAuth(BoardApiClient boardApi) {
            return new JwtAuth(mock(FeeScheduleRepository.class), mock(ChargeRepository.class),
                    mock(PaymentRepository.class), mock(ExpenseRepository.class), boardApi);
        }
    }

    @Autowired WebApplicationContext wac;
    @Autowired JwtService jwt;
    @Autowired AccountStatementService statements;
    @Autowired BoardApiClient boardApi;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(statements, boardApi);
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        when(boardApi.getUnit(eq(UNIT), anyString()))
                .thenReturn(new BoardApiClient.UnitRef(UNIT, "A-1", "res-1", "b1", ORG));
        Instant t = Instant.parse("2026-12-10T15:00:00Z");
        var rejected = new PaymentResponse("p1", "b1", ORG, UNIT, List.of(), new BigDecimal("100.00"),
                PaymentMethod.TRANSFER, null, ReconciliationStatus.REJECTED, "staff-sub-1", t, t, t, t,
                "El monto no coincide", "staff-sub-1");
        var ok = new PaymentResponse("p2", "b1", ORG, UNIT, List.of(), new BigDecimal("50.00"),
                PaymentMethod.CASH, null, ReconciliationStatus.RECONCILED, "staff-sub-2", t, t, t, t, null, null);
        when(statements.forUnit(eq(ORG), eq(UNIT), anyInt(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(new AccountStatementResponse(UNIT, "b1", BigDecimal.ZERO, BigDecimal.ZERO,
                        BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(rejected, ok), null, null, null));
    }

    private String bearer(String sub, String role) {
        return "Bearer " + jwt.generate(sub, sub + "@x.mx", List.of(new JwtService.OrgRole(ORG, role)), 1L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
    }

    @Test
    void residentGetsReasonButNoStaffIds() throws Exception {
        mvc.perform(get(URL).param("orgId", ORG).param("unitId", UNIT).header("Authorization", bearer("res-1", "CONDOMINO")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payments[0].reconciliationStatus").value("REJECTED"))
                .andExpect(jsonPath("$.payments[0].rejectionReason").value("El monto no coincide"))
                .andExpect(jsonPath("$.payments[0].rejectedBy").doesNotExist())
                .andExpect(jsonPath("$.payments[0].reconciledBy").doesNotExist())
                .andExpect(jsonPath("$.payments[1].reconciledBy").doesNotExist())
                .andExpect(jsonPath("$.payments[1].reconciledAt").exists());
    }

    @Test
    void staffStillSeesEverything() throws Exception {
        when(boardApi.getUnit(eq(UNIT), anyString()))
                .thenReturn(new BoardApiClient.UnitRef(UNIT, "A-1", "res-1", "b1", ORG));
        mvc.perform(get(URL).param("orgId", ORG).param("unitId", UNIT).header("Authorization", bearer("adm-1", "ADMINISTRADOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payments[0].rejectionReason").value("El monto no coincide"))
                .andExpect(jsonPath("$.payments[0].rejectedBy").value("staff-sub-1"))
                .andExpect(jsonPath("$.payments[1].reconciledBy").value("staff-sub-2"));
    }

    @Test
    void otherResidentIs403() throws Exception {
        mvc.perform(get(URL).param("orgId", ORG).param("unitId", UNIT).header("Authorization", bearer("res-2", "CONDOMINO")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(statements);
    }
}
