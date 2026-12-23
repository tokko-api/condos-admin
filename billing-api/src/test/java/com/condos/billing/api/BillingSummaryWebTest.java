package com.condos.billing.api;

import com.condos.billing.api.dto.BillingSummaryRes;
import com.condos.billing.config.JwtAuthFilter;
import com.condos.billing.config.SecurityConfig;
import com.condos.billing.model.Payment;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.security.JwtAuth;
import com.condos.billing.service.BoardApiClient;
import com.condos.billing.service.PaymentBulkImportService;
import com.condos.billing.service.PaymentService;
import com.condos.billing.stats.BillingStatsService;
import com.condos.shared.security.AccountVersionChecker;
import com.condos.shared.security.JwtService;
import com.condos.shared.web.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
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

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S5-01 (S3-08): matriz HTTP con el SecurityConfig, el JwtAuthFilter, el JwtAuth y el GlobalExceptionHandler
 * REALES: 401 sin token, 403 para OPERATIVO / CONDOMINO / otra org, 200 para ADMIN/SUP, 400 de period y de motivo.
 */
@SpringJUnitWebConfig(BillingSummaryWebTest.Cfg.class)
@TestPropertySource(properties = {
        "app.security.jwt.secret=test-secret-test-secret-test-secret-123456",
        "app.security.jwt.issuer=condos-test",
        "app.security.jwt.expires-minutes=5",
        "internal.billing-board.secret=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
class BillingSummaryWebTest {

    static final String ORG_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String ORG_B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final String SUMMARY = "/condos/api/billing/stats/summary";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, JwtAuthFilter.class, BillingStatsController.class, PaymentController.class,
            GlobalExceptionHandler.class})
    static class Cfg {
        @Bean JwtService jwtService() { return new JwtService(); }
        @Bean AccountVersionChecker accountVersionChecker() { return (sub, ver) -> true; }
        @Bean BillingStatsService billingStatsService() { return mock(BillingStatsService.class); }
        @Bean PaymentService paymentService() { return mock(PaymentService.class); }
        @Bean PaymentBulkImportService paymentBulkImportService() { return mock(PaymentBulkImportService.class); }
        @Bean PaymentRepository paymentRepository() { return mock(PaymentRepository.class); }
        @Bean BoardApiClient boardApiClient() { return mock(BoardApiClient.class); }

        @Bean
        JwtAuth jwtAuth(PaymentRepository payments, BoardApiClient boardApi) {
            return new JwtAuth(mock(FeeScheduleRepository.class), mock(ChargeRepository.class), payments,
                    mock(ExpenseRepository.class), boardApi);
        }
    }

    @Autowired WebApplicationContext wac;
    @Autowired JwtService jwt;
    @Autowired BillingStatsService stats;
    @Autowired PaymentService paymentService;
    @Autowired PaymentRepository paymentRepo;
    @Autowired BoardApiClient boardApi;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(stats, paymentService, paymentRepo, boardApi);
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
        doReturn(new BillingSummaryRes("2026-12", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, 1, 18.4,
                new BillingSummaryRes.PendingReconciliation(2, new BigDecimal("3600.00")), List.of()))
                .when(stats).summary(eq(ORG_A), any());
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(Payment.builder().id("p1").orgId(ORG_A).build()));
    }

    private String bearer(String org, String role) {
        return "Bearer " + jwt.generate("u1", "u@x.mx", List.of(new JwtService.OrgRole(org, role)), 1L, com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
    }

    @Test
    void noTokenIs401() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", ORG_A)).andExpect(status().isUnauthorized());
        verifyNoInteractions(stats);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPERATIVO", "CONDOMINO"})
    void nonStaffRolesAre403(String role) throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", ORG_A).header("Authorization", bearer(ORG_A, role)))
                .andExpect(status().isForbidden());
        verify(stats, never()).summary(any(), any());
    }

    @Test
    void adminOfOtherOrgIs403() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", ORG_A).header("Authorization", bearer(ORG_B, "ADMINISTRADOR")))
                .andExpect(status().isForbidden());
        verify(stats, never()).summary(any(), any());
    }

    @Test
    void adminOfOrgGetsSummary() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", ORG_A).param("period", "2026-12")
                        .header("Authorization", bearer(ORG_A, "ADMINISTRADOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delinquencyRate").value(18.4))
                .andExpect(jsonPath("$.pendingReconciliation.count").value(2));
        verify(stats).summary(ORG_A, "2026-12");
    }

    /** S6-01 (ARQ-39): el SUPERVISOR recibe el resumen limitado a sus boards, resueltos en board-api. */
    @Test
    void supervisorGetsSummaryScopedToAssignedBoards() throws Exception {
        when(boardApi.listBoards(eq(ORG_A), anyString())).thenReturn(List.of(
                new BoardApiClient.BoardListRef("b1", ORG_A, "u1"),
                new BoardApiClient.BoardListRef("b2", ORG_A, "otro")));
        doReturn(new BillingSummaryRes("2026-12", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 1, 5.0,
                new BillingSummaryRes.PendingReconciliation(1, BigDecimal.ONE), List.of()))
                .when(stats).summary(eq(ORG_A), any(), any());
        mvc.perform(get(SUMMARY).param("orgId", ORG_A).param("period", "2026-12")
                        .header("Authorization", bearer(ORG_A, "SUPERVISOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delinquencyRate").value(5.0));
        verify(stats).summary(ORG_A, "2026-12", java.util.Set.of("b1"));
        verify(stats, never()).summary(ORG_A, "2026-12");
    }

    @Test
    void superadminGetsSummaryOfAnyOrg() throws Exception {
        mvc.perform(get(SUMMARY).param("orgId", ORG_A).param("period", "2026-12")
                        .header("Authorization", bearer(ORG_B, "SUPERADMIN")))
                .andExpect(status().isOk());
        verify(stats).summary(ORG_A, "2026-12");
    }

    @Test
    void invalidPeriodIs400() throws Exception {
        doThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "period debe tener formato AAAA-MM"))
                .when(stats).summary(ORG_A, "2026-13");
        mvc.perform(get(SUMMARY).param("orgId", ORG_A).param("period", "2026-13")
                        .header("Authorization", bearer(ORG_A, "ADMINISTRADOR")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectPassesReasonToService() throws Exception {
        when(paymentService.reconcile(eq("p1"), eq(false), any(), any()))
                .thenReturn(Payment.builder().id("p1").orgId(ORG_A).rejectionReason("Monto distinto").build());
        mvc.perform(post("/condos/api/billing/payments/p1/reconcile").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":false,\"reason\":\"Monto distinto\"}")
                        .header("Authorization", bearer(ORG_A, "ADMINISTRADOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rejectionReason").value("Monto distinto"));
        verify(paymentService).reconcile("p1", false, "Monto distinto", "u1");
    }

    @Test
    void rejectByOperativoIs403() throws Exception {
        mvc.perform(post("/condos/api/billing/payments/p1/reconcile").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":false,\"reason\":\"Monto distinto\"}")
                        .header("Authorization", bearer(ORG_A, "OPERATIVO")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(paymentService);
    }
}
