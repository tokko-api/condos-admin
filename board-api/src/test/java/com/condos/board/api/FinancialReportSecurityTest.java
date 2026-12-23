package com.condos.board.api;

import com.condos.board.evidence.CodedException;
import com.condos.board.finance.FinanceFixtures;
import com.condos.board.finance.FinancialReport;
import com.condos.board.finance.FinancialReportService;
import com.condos.board.finance.OpeningBalanceStore;
import com.condos.board.model.Board;
import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import com.condos.board.report.ReportConcurrency;
import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;

import static com.condos.board.api.BoardControllersSecurityTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S11-06 (BE-11.6-4): matriz con los @PreAuthorize reales del reporte financiero y del saldo inicial.
 * Lectura: ADMINISTRADOR de la org, SUPERVISOR solo de SUS condominios, SUPERADMIN y residente ACTIVO de ESE board.
 * IDOR: otra org, otro condominio de la misma org (supervisor y residente), board inexistente → 403.
 * Versión: un residente recibe SIEMPRE residentes (aunque pida admin); el personal elige. Saldo inicial: solo
 * ADMINISTRADOR/SUPERADMIN. PDF con el límite de concurrencia por org (429 REPORT_BUSY).
 */
@SpringJUnitConfig(FinancialReportSecurityTest.Cfg.class)
class FinancialReportSecurityTest {

    @Configuration
    @EnableMethodSecurity
    @Import(FinancialReportController.class)
    static class Cfg {
        @Bean BoardRepository boardRepository() { return mock(BoardRepository.class); }
        @Bean UnitRepository unitRepository() { return mock(UnitRepository.class); }
        @Bean FinancialReportService financialReportService() { return mock(FinancialReportService.class); }
        @Bean ReportConcurrency reportConcurrency() { return new ReportConcurrency(); }

        @Bean
        JwtAuth jwtAuth(BoardRepository b, UnitRepository u) {
            return new JwtAuth(b, mock(TaskRepository.class), u, mock(AmenityRepository.class),
                    mock(ReservationRepository.class), mock(AnnouncementRepository.class));
        }
    }

    @Autowired FinancialReportController ctl;
    @Autowired BoardRepository boards;
    @Autowired UnitRepository units;
    @Autowired FinancialReportService service;
    @Autowired ReportConcurrency concurrency;

    @BeforeEach
    void data() {
        reset(boards, units, service);
        var a1 = new Board(); a1.id = "A1"; a1.orgId = "A"; a1.name = "Torres del Sol"; a1.supervisorUserId = "sup";
        var a2 = new Board(); a2.id = "A2"; a2.orgId = "A"; a2.name = "Bosques";
        var b1 = new Board(); b1.id = "B1"; b1.orgId = "B"; b1.name = "Otro";
        when(boards.findById("A1")).thenReturn(Optional.of(a1));
        when(boards.findById("A2")).thenReturn(Optional.of(a2));
        when(boards.findById("B1")).thenReturn(Optional.of(b1));
        when(boards.findById("NOPE")).thenReturn(Optional.empty());
        Unit u = Unit.newUnit("A", "A1", "Casa 12", null, "res", null);
        when(units.findByBoardIdAndResidentUserIdAndStatus(anyString(), anyString(), any())).thenReturn(List.of());
        when(units.findByBoardIdAndResidentUserIdAndStatus("A1", "res", UnitStatus.ACTIVE)).thenReturn(List.of(u));
        when(service.period(anyString())).thenReturn(YearMonth.of(2026, 12));
        when(service.board(anyString())).thenAnswer(i -> boards.findById(i.getArgument(0)).orElseThrow());
        when(service.build(anyString(), any(), any(), eq(FinancialReport.ADMIN), anyBoolean())).thenReturn(FinanceFixtures.report(4, 4, false));
        when(service.build(anyString(), any(), any(), eq(FinancialReport.RESIDENTS), anyBoolean())).thenReturn(FinanceFixtures.report(4, 4, true));
        when(service.saveOpening(anyString(), any(), any(), any())).thenReturn(new OpeningBalanceStore.OpeningBalance("A1", "A",
                new BigDecimal("1000.00"), LocalDate.of(2026, 9, 1), "adm", FinanceFixtures.GEN, 1));
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    private void get(Authentication a, String board, boolean allowed) {
        login(a);
        if (allowed) assertAllowed(() -> ctl.get(board, "2026-12", null, a));
        else assertDenied(() -> ctl.get(board, "2026-12", null, a));
    }

    private void pdf(Authentication a, String board, boolean allowed) {
        login(a);
        if (allowed) assertAllowed(() -> ctl.pdf(board, "2026-12", null, a));
        else assertDenied(() -> ctl.pdf(board, "2026-12", null, a));
    }

    @Test
    void readMatrixWithIdor() {
        get(auth("adm", "A", "ADMINISTRADOR"), "A1", true);
        get(auth("sup", "A", "SUPERVISOR"), "A1", true);
        get(auth("sup", "A", "SUPERVISOR"), "A2", false);   // S7-01: condominio de la org no asignado
        get(auth("root", ROOT, "SUPERADMIN"), "A1", true);
        get(auth("res", "A", "CONDOMINO"), "A1", true);     // cualquiera de las personas de la unidad
        get(auth("res", "A", "CONDOMINO"), "A2", false);    // residente de A1 pide otro condominio
        get(auth("res", "A", "CONDOMINO"), "B1", false);    // otra org
        get(auth("other", "A", "CONDOMINO"), "A1", false);  // condómino sin unidad en el board
        get(auth("op", "A", "OPERATIVO"), "A1", false);     // operativo no ve finanzas
        get(auth("admB", "B", "ADMINISTRADOR"), "A1", false);
        get(auth("adm", "A", "ADMINISTRADOR"), "B1", false); // mi org en el token, recurso de otra org
        get(auth("adm", "A", "ADMINISTRADOR"), "NOPE", false);
    }

    @Test
    void pdfMatrix() {
        pdf(auth("adm", "A", "ADMINISTRADOR"), "A1", true);
        pdf(auth("sup", "A", "SUPERVISOR"), "A2", false);
        pdf(auth("res", "A", "CONDOMINO"), "A1", true);
        pdf(auth("res", "A", "CONDOMINO"), "A2", false);
        pdf(auth("admB", "B", "ADMINISTRADOR"), "A1", false);
    }

    @Test
    void residentAlwaysGetsTheResidentsVersion() {
        var res = auth("res", "A", "CONDOMINO");
        login(res);
        var r = ctl.get("A1", "2026-12", "admin", res).getBody();
        assertThat(r.audience()).isEqualTo(FinancialReport.RESIDENTS);
        verify(service).build("A1", YearMonth.of(2026, 12), "res", FinancialReport.RESIDENTS, false);
        ctl.pdf("A1", "2026-12", null, res);
        verify(service, times(2)).build("A1", YearMonth.of(2026, 12), "res", FinancialReport.RESIDENTS, false);
    }

    @Test
    void staffChoosesAndOnlyAdminCanEdit() {
        var adm = auth("adm", "A", "ADMINISTRADOR");
        login(adm);
        ctl.get("A1", "2026-12", null, adm);
        verify(service).build("A1", YearMonth.of(2026, 12), "adm", FinancialReport.ADMIN, true);
        ctl.get("A1", "2026-12", "residents", adm);
        verify(service).build("A1", YearMonth.of(2026, 12), "adm", FinancialReport.RESIDENTS, true);
        var sup = auth("sup", "A", "SUPERVISOR");
        login(sup);
        ctl.get("A1", "2026-12", null, sup);
        verify(service).build("A1", YearMonth.of(2026, 12), "sup", FinancialReport.ADMIN, false);
        var res = ctl.pdf("A1", "2026-12", "residents", sup);
        assertThat(res.getHeaders().getFirst("Content-Disposition")).contains("reporte-financiero-residentes-torres-del-sol-2026-12.pdf");
        assertThat(res.getHeaders().getCacheControl()).contains("no-store");
    }

    @Test
    void openingBalanceWriteMatrix() {
        var body = new FinancialReportController.OpeningBalanceRequest(new BigDecimal("1000.00"), "2026-09-01");
        java.util.function.BiConsumer<Authentication, Boolean> put = (a, ok) -> {
            login(a);
            if (ok) assertAllowed(() -> ctl.setOpening("A1", body, a));
            else assertDenied(() -> ctl.setOpening("A1", body, a));
        };
        put.accept(auth("adm", "A", "ADMINISTRADOR"), true);
        put.accept(auth("root", ROOT, "SUPERADMIN"), true);
        put.accept(auth("sup", "A", "SUPERVISOR"), false);   // el supervisor lo ve, no lo registra
        put.accept(auth("op", "A", "OPERATIVO"), false);
        put.accept(auth("res", "A", "CONDOMINO"), false);
        put.accept(auth("admB", "B", "ADMINISTRADOR"), false);
        put.accept(auth("mix", "B", "ADMINISTRADOR", "A", "CONDOMINO"), false);
        verify(service, times(2)).saveOpening(eq("A1"), any(), eq("2026-09-01"), any());
    }

    @Test
    void pdfConcurrencyLimitIs429AndReleases() {
        var adm = auth("adm", "A", "ADMINISTRADOR");
        login(adm);
        assertThat(concurrency.tryAcquire("A")).isTrue();
        assertThat(concurrency.tryAcquire("A")).isTrue();
        try {
            assertThatThrownBy(() -> ctl.pdf("A1", "2026-12", null, adm)).isInstanceOf(CodedException.class)
                    .satisfies(e -> {
                        assertThat(((CodedException) e).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(((CodedException) e).code()).isEqualTo("REPORT_BUSY");
                    });
        } finally {
            concurrency.release("A");
            concurrency.release("A");
        }
        // Si el armado falla, el lugar se libera (no quedan contadores huérfanos).
        when(service.build(anyString(), any(), any(), anyString(), anyBoolean())).thenThrow(new IllegalStateException("x"));
        assertThatThrownBy(() -> ctl.pdf("A1", "2026-12", null, adm)).isInstanceOf(IllegalStateException.class);
        assertThat(concurrency.tryAcquire("A")).isTrue();
        assertThat(concurrency.tryAcquire("A")).isTrue();
        concurrency.release("A");
        concurrency.release("A");
    }
}
