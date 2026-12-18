package com.condos.billing.api;

import com.condos.billing.api.dto.GenerateChargesRequest;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.security.JwtAuth;
import com.condos.billing.service.AccountStatementService;
import com.condos.billing.service.BoardApiClient;
import com.condos.billing.service.BoardApiClient.BoardRef;
import com.condos.billing.service.BoardApiClient.UnitRef;
import com.condos.billing.service.ChargeService;
import com.condos.billing.service.PaymentBulkImportService;
import com.condos.billing.service.PaymentService;
import com.condos.billing.stats.BillingStatsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.List;

import static com.condos.billing.security.TestAuth.TOKEN;
import static com.condos.billing.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S1-04: evalúa los @PreAuthorize REALES de los controllers de billing con un
 * contexto Spring mínimo (@EnableMethodSecurity + bean "jwtAuth"), sin Boot ni
 * Mongo. AccessDeniedException ≡ 403 vía GlobalExceptionHandler.
 */
@SpringJUnitConfig(BillingControllersSecurityTest.Cfg.class)
class BillingControllersSecurityTest {

    @Configuration
    @EnableMethodSecurity
    @Import({ChargeController.class, AccountStatementController.class, BillingStatsController.class,
            PaymentController.class, FeeScheduleController.class, ExpenseController.class,
            PaymentReminderController.class})
    static class Cfg {
        @Bean BoardApiClient boardApiClient() { return mock(BoardApiClient.class); }
        @Bean ChargeService chargeService() { return mock(ChargeService.class); }
        @Bean AccountStatementService accountStatementService() { return mock(AccountStatementService.class); }
        @Bean BillingStatsService billingStatsService() { return mock(BillingStatsService.class); }
        @Bean PaymentService paymentService() { return mock(PaymentService.class); }
        @Bean PaymentBulkImportService paymentBulkImportService() { return mock(PaymentBulkImportService.class); }
        @Bean com.condos.billing.service.FeeScheduleService feeScheduleService() { return mock(com.condos.billing.service.FeeScheduleService.class); }
        @Bean com.condos.billing.service.ExpenseService expenseService() { return mock(com.condos.billing.service.ExpenseService.class); }
        @Bean com.condos.billing.service.PaymentReminderService paymentReminderService() { return mock(com.condos.billing.service.PaymentReminderService.class); }

        @Bean
        JwtAuth jwtAuth(BoardApiClient boardApi) {
            return new JwtAuth(mock(FeeScheduleRepository.class), mock(ChargeRepository.class),
                    mock(PaymentRepository.class), mock(ExpenseRepository.class), boardApi);
        }
    }

    @Autowired ChargeController charges;
    @Autowired AccountStatementController statements;
    @Autowired BillingStatsController stats;
    @Autowired BoardApiClient boardApi;
    @Autowired ChargeService chargeService;
    @Autowired AccountStatementService statementService;
    @Autowired BillingStatsService statsService;
    @Autowired PaymentController paymentsCtl;
    @Autowired FeeScheduleController schedulesCtl;
    @Autowired ExpenseController expensesCtl;
    @Autowired PaymentReminderController remindersCtl;
    @Autowired PaymentService paymentService;
    @Autowired PaymentBulkImportService bulkImport;
    @Autowired com.condos.billing.service.FeeScheduleService scheduleService;
    @Autowired com.condos.billing.service.ExpenseService expenseService;
    @Autowired com.condos.billing.service.PaymentReminderService reminderService;

    private final MockHttpServletRequest http = new MockHttpServletRequest();

    @BeforeEach
    void setUp() {
        reset(boardApi, chargeService, statementService, statsService, paymentService, bulkImport,
                scheduleService, expenseService, reminderService);
        http.addHeader("Authorization", "Bearer " + TOKEN);
        when(boardApi.getBoard("A1", TOKEN)).thenReturn(new BoardRef("A1", "A", "u"));      // S7-01: A1 lo supervisa "u"
        when(boardApi.getBoard("A2", TOKEN)).thenReturn(new BoardRef("A2", "A", "otro"));   // misma org, otro supervisor
        when(boardApi.getUnit("A2-1", TOKEN)).thenReturn(new UnitRef("A2-1", "201", "res2", "A2", "A"));
        when(boardApi.getBoard("B1", TOKEN)).thenReturn(new BoardRef("B1", "B"));
        when(boardApi.getUnit("A1-1", TOKEN)).thenReturn(new UnitRef("A1-1", "101", "res", "A1", "A"));
        when(boardApi.getUnit("B1-1", TOKEN)).thenReturn(new UnitRef("B1-1", "101", "otro", "B1", "B"));
        when(chargeService.listByBoard(any(), any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Page.empty());
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static Authentication loginAs(Authentication a) {
        SecurityContextHolder.getContext().setAuthentication(a);
        return a;
    }

    @Test
    void qa08_listChargesOfForeignBoardIsDenied() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertThatThrownBy(() -> charges.list("A", null, "B1", null, 0, 50, "dueDate", null))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(chargeService);
    }

    @Test
    void qa09_generateChargesForForeignBoardIsDenied() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertThatThrownBy(() -> charges.generate("A", new GenerateChargesRequest("B1", "2026-12"), http, SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(AccessDeniedException.class);
        verify(chargeService, never()).generateForPeriod(any(), any(), any(), any(), any());
    }

    @Test
    void qa10_accountStatementOfForeignUnitIsDenied() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertThatThrownBy(() -> statements.forUnit("A", "B1-1", 0, 100, 0, 100, "asc", SecurityContextHolder.getContext().getAuthentication())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> statements.summary("A", "B1-1")).isInstanceOf(AccessDeniedException.class); // S3-05
        verifyNoInteractions(statementService);
    }

    @Test
    void positive_adminOfAOnOwnResources() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        charges.list("A", null, "A1", null, 0, 50, "dueDate", null);
        charges.generate("A", new GenerateChargesRequest("A1", "2026-12"), http, SecurityContextHolder.getContext().getAuthentication());
        statements.forUnit("A", "A1-1", 0, 100, 0, 100, "asc", SecurityContextHolder.getContext().getAuthentication());
        verify(chargeService).listByBoard(eq("A"), eq("A1"), any(), anyInt(), anyInt(), any(), any());
        verify(chargeService).generateForPeriod("A", "A1", "2026-12", TOKEN, "u");
        verify(statementService).forUnit(eq("A"), eq("A1-1"), anyInt(), anyInt(), anyInt(), anyInt(), any());
    }

    @Test
    void positive_residentReadsOwnUnitStatement() {
        loginAs(auth("res", "A", "CONDOMINO"));
        statements.forUnit("A", "A1-1", 0, 100, 0, 100, "asc", SecurityContextHolder.getContext().getAuthentication());
        verify(statementService).forUnit(eq("A"), eq("A1-1"), anyInt(), anyInt(), anyInt(), anyInt(), any());
    }

    @Test
    void residentCannotReadOtherUnitStatement() {
        loginAs(auth("res", "A", "CONDOMINO"));
        assertThatThrownBy(() -> statements.forUnit("B", "B1-1", 0, 100, 0, 100, "asc", SecurityContextHolder.getContext().getAuthentication())).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void positive_residentCollectionMine() {
        loginAs(auth("res", "A", "CONDOMINO"));
        when(boardApi.listMyUnits(TOKEN)).thenReturn(List.of(new UnitRef("A1-1", "101", "res", "A1", "A")));
        when(statsService.collectionByBoard("A", null)).thenReturn(List.of());
        stats.collectionForMyBoard("A", "A1", null);
        verify(statsService).collectionByBoard("A", null);
    }

    @Test
    void residentCollectionMineOfOtherBoardIsDenied() {
        loginAs(auth("res", "A", "CONDOMINO"));
        when(boardApi.listMyUnits(TOKEN)).thenReturn(List.of(new UnitRef("A1-1", "101", "res", "A1", "A")));
        assertThatThrownBy(() -> stats.collectionForMyBoard("A", "A2", null)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void failClosed_boardApiDown() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        when(boardApi.getBoard("A1", TOKEN)).thenThrow(new RuntimeException("connect timed out"));
        assertThatThrownBy(() -> charges.list("A", null, "A1", null, 0, 50, "dueDate", null))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(chargeService);
    }

    // ---------- S1-13: FeeSchedule, Expense, Payment y PaymentReminder (SEC-09) ----------

    static void assertAllowed(Runnable call) {
        try {
            call.run();
        } catch (AccessDeniedException e) {
            org.assertj.core.api.Assertions.fail("se esperaba acceso permitido", e);
        } catch (RuntimeException ignored) {
            // fallo posterior a la autorización (servicio mock): irrelevante aquí
        }
    }

    private static com.condos.billing.api.dto.CreatePaymentRequest payment(String unitId) {
        return new com.condos.billing.api.dto.CreatePaymentRequest(unitId, List.of("c1"),
                new java.math.BigDecimal("10.00"), com.condos.billing.model.PaymentMethod.TRANSFER, null);
    }

    @Test
    void feeSchedule_createAndList() {
        var admin = loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertAllowed(() -> schedulesCtl.create("A1", "A", null, admin));
        assertAllowed(() -> schedulesCtl.list("A1", "A", 0, 50, "createdAt", null));
        assertThatThrownBy(() -> schedulesCtl.create("B1", "A", null, admin)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> schedulesCtl.list("B1", "A", 0, 50, "createdAt", null)).isInstanceOf(AccessDeniedException.class);
        // OPERATIVO no crea cuotas
        var op = loginAs(auth("op", "A", "OPERATIVO"));
        assertThatThrownBy(() -> schedulesCtl.create("A1", "A", null, op)).isInstanceOf(AccessDeniedException.class);
        verify(scheduleService, never()).list(eq("B"), any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    void expense_createAndList() {
        var op = loginAs(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> expensesCtl.create("A1", "A", null, op));
        assertAllowed(() -> expensesCtl.listByBoard("A1", "A", null, false, 0, 50, "expenseDate", null));
        assertThatThrownBy(() -> expensesCtl.create("B1", "A", null, op)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> expensesCtl.listByBoard("B1", "A", null, false, 0, 50, "expenseDate", null))
                .isInstanceOf(AccessDeniedException.class);
        var res = loginAs(auth("res", "A", "CONDOMINO"));
        assertThatThrownBy(() -> expensesCtl.create("A1", "A", null, res)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void payment_create() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertAllowed(() -> paymentsCtl.create("A1", "A", payment("A1-1")));
        assertThatThrownBy(() -> paymentsCtl.create("B1", "A", payment("A1-1"))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> paymentsCtl.create("A1", "A", payment("B1-1"))).isInstanceOf(AccessDeniedException.class);
        verify(paymentService, times(1)).create(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void payment_listByUnitOrBoard() {
        loginAs(auth("u", "A", "SUPERVISOR"));
        assertAllowed(() -> paymentsCtl.list("A", "A1-1", null, null, 0, 50, "createdAt", null));
        assertAllowed(() -> paymentsCtl.list("A", null, "A1", null, 0, 50, "createdAt", null));
        assertThatThrownBy(() -> paymentsCtl.list("A", "B1-1", null, null, 0, 50, "createdAt", null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> paymentsCtl.list("A", null, "B1", null, 0, 50, "createdAt", null))
                .isInstanceOf(AccessDeniedException.class);
        // S7-01 (ARQ-39b): board/unidad de la MISMA org que no supervisa → 403
        assertThatThrownBy(() -> paymentsCtl.list("A", null, "A2", null, 0, 50, "createdAt", null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> paymentsCtl.list("A", "A2-1", null, null, 0, 50, "createdAt", null))
                .isInstanceOf(AccessDeniedException.class);
        // El ADMINISTRADOR sí entra a A2
        loginAs(auth("adm", "A", "ADMINISTRADOR"));
        assertAllowed(() -> paymentsCtl.list("A", null, "A2", null, 0, 50, "createdAt", null));
    }

    @Test
    void supervisorScope_boardApiDown_failsClosedWith503() {
        // S7-01 / ARQ-47: si board-api no responde al resolver el board del supervisor → 503, nunca acceso.
        when(boardApi.getBoard("A1", TOKEN)).thenThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "down"));
        loginAs(auth("u", "A", "SUPERVISOR"));
        assertThatThrownBy(() -> paymentsCtl.list("A", null, "A1", null, 0, 50, "createdAt", null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .extracting(e -> ((org.springframework.web.server.ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(503);
    }

    @Test
    void payment_bulkImport() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertAllowed(() -> paymentsCtl.bulkImportPayments("A1", "A", new com.condos.billing.api.dto.BulkImportPaymentsRequest(List.of()), http));
        assertThatThrownBy(() -> paymentsCtl.bulkImportPayments("B1", "A", new com.condos.billing.api.dto.BulkImportPaymentsRequest(List.of()), http))
                .isInstanceOf(AccessDeniedException.class);
        loginAs(auth("op", "A", "OPERATIVO"));
        assertThatThrownBy(() -> paymentsCtl.bulkImportPayments("A1", "A", new com.condos.billing.api.dto.BulkImportPaymentsRequest(List.of()), http))
                .isInstanceOf(AccessDeniedException.class);
        verify(bulkImport, times(1)).importPayments(any(), any(), any(), any());
    }

    @Test
    void paymentReminder() {
        loginAs(auth("op", "A", "OPERATIVO"));
        assertAllowed(() -> remindersCtl.send("A", "A1-1", http));
        assertThatThrownBy(() -> remindersCtl.send("A", "B1-1", http)).isInstanceOf(AccessDeniedException.class);
        loginAs(auth("res", "A", "CONDOMINO"));
        assertThatThrownBy(() -> remindersCtl.send("A", "A1-1", http)).isInstanceOf(AccessDeniedException.class);
        verify(reminderService, times(1)).sendReminder(any(), any());
    }
}
