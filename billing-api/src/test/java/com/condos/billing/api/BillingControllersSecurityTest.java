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
            PaymentController.class})
    static class Cfg {
        @Bean BoardApiClient boardApiClient() { return mock(BoardApiClient.class); }
        @Bean ChargeService chargeService() { return mock(ChargeService.class); }
        @Bean AccountStatementService accountStatementService() { return mock(AccountStatementService.class); }
        @Bean BillingStatsService billingStatsService() { return mock(BillingStatsService.class); }
        @Bean PaymentService paymentService() { return mock(PaymentService.class); }
        @Bean PaymentBulkImportService paymentBulkImportService() { return mock(PaymentBulkImportService.class); }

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

    private final MockHttpServletRequest http = new MockHttpServletRequest();

    @BeforeEach
    void setUp() {
        reset(boardApi, chargeService, statementService, statsService);
        http.addHeader("Authorization", "Bearer " + TOKEN);
        when(boardApi.getBoard("A1", TOKEN)).thenReturn(new BoardRef("A1", "A"));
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
        assertThatThrownBy(() -> charges.generate("A", new GenerateChargesRequest("B1", "2026-12"), http))
                .isInstanceOf(AccessDeniedException.class);
        verify(chargeService, never()).generateForPeriod(any(), any(), any(), any());
    }

    @Test
    void qa10_accountStatementOfForeignUnitIsDenied() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        assertThatThrownBy(() -> statements.forUnit("A", "B1-1")).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(statementService);
    }

    @Test
    void positive_adminOfAOnOwnResources() {
        loginAs(auth("u", "A", "ADMINISTRADOR"));
        charges.list("A", null, "A1", null, 0, 50, "dueDate", null);
        charges.generate("A", new GenerateChargesRequest("A1", "2026-12"), http);
        statements.forUnit("A", "A1-1");
        verify(chargeService).listByBoard(eq("A"), eq("A1"), any(), anyInt(), anyInt(), any(), any());
        verify(chargeService).generateForPeriod("A", "A1", "2026-12", TOKEN);
        verify(statementService).forUnit("A", "A1-1");
    }

    @Test
    void positive_residentReadsOwnUnitStatement() {
        loginAs(auth("res", "A", "CONDOMINO"));
        statements.forUnit("A", "A1-1");
        verify(statementService).forUnit("A", "A1-1");
    }

    @Test
    void residentCannotReadOtherUnitStatement() {
        loginAs(auth("res", "A", "CONDOMINO"));
        assertThatThrownBy(() -> statements.forUnit("B", "B1-1")).isInstanceOf(AccessDeniedException.class);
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
}
