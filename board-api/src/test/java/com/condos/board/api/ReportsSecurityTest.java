package com.condos.board.api;

import com.condos.board.repository.*;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardReportsService;
import com.condos.board.stats.TaskStatsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;

import static com.condos.board.api.BoardControllersSecurityTest.*;
import static org.mockito.Mockito.mock;

/**
 * S3-12 (SEC-10, QA-S3-12a): matriz de autorización de los 9 endpoints de reportes y estadísticas de tareas
 * con los @PreAuthorize reales: ADMIN/SUPERVISOR de A → A permitido; → B 403; CONDOMINO/OPERATIVO de A 403;
 * SUPERADMIN permitido con cualquier org (sin sesión lo corta antes la cadena de filtros: anyRequest().authenticated()).
 */
@SpringJUnitConfig(ReportsSecurityTest.Cfg.class)
class ReportsSecurityTest {

    @Configuration
    @EnableMethodSecurity
    @Import({ReportsController.class, TaskStatsController.class})
    static class Cfg {
        @Bean BoardReportsService boardReportsService() { return mock(BoardReportsService.class); }
        @Bean TaskStatsService taskStatsService() { return mock(TaskStatsService.class); }

        @Bean
        JwtAuth jwtAuth() {
            return new JwtAuth(mock(BoardRepository.class), mock(TaskRepository.class), mock(UnitRepository.class),
                    mock(AmenityRepository.class), mock(ReservationRepository.class), mock(AnnouncementRepository.class));
        }
    }

    @Autowired ReportsController reports;
    @Autowired TaskStatsController stats;

    static final LocalDate F = LocalDate.of(2026, 12, 1), T = LocalDate.of(2026, 12, 31);

    /** Los 9 endpoints, parametrizados por orgId. */
    List<Consumer<String>> endpoints() {
        return List.of(
                org -> reports.get(org, F, T, cur()),
                org -> reports.exportCsv(org, F, T, cur()),
                org -> reports.exportXlsx(org, F, T, cur()),
                org -> reports.exportPdf(org, F, T, cur()),
                org -> stats.open(org, cur()),
                org -> stats.overdue(org, cur()),
                org -> stats.done30d(org, cur()),
                org -> stats.byDay(org, F, T, cur()),
                org -> stats.byBoard(org, F, T, cur()));
    }

    static Authentication cur() {
        return SecurityContextHolder.getContext().getAuthentication();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void each(Authentication a, String org, boolean allowed) {
        login(a);
        for (var e : endpoints()) {
            if (allowed) assertAllowed(() -> e.accept(org));
            else assertDenied(() -> e.accept(org));
        }
    }

    @Test
    void adminAndSupervisorOfOwnOrgAreAllowed() {
        each(auth("adm", "A", "ADMINISTRADOR"), "A", true);
        each(auth("sup", "A", "SUPERVISOR"), "A", true);
    }

    @Test
    void staffOfAnotherOrgIsDenied() {
        each(auth("adm", "A", "ADMINISTRADOR"), "B", false);
        each(auth("sup", "A", "SUPERVISOR"), "B", false);
    }

    @Test
    void condominoAndOperativoAreDenied() {
        each(auth("res", "A", "CONDOMINO"), "A", false);
        each(auth("op", "A", "OPERATIVO"), "A", false);
        // admin en A y condómino en B no ve los reportes de B
        each(auth("mix", "A", "ADMINISTRADOR", "B", "CONDOMINO"), "B", false);
    }

    @Test
    void superadminIsAllowedAnyOrg() {
        each(auth("root", ROOT, "SUPERADMIN"), "A", true);
        each(auth("root", ROOT, "SUPERADMIN"), "B", true);
    }
}
