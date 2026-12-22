package com.condos.board.report;

import com.condos.board.api.WorkReportController;
import com.condos.board.evidence.CodedException;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S9-02 (ARQ-54): como máximo 2 PDFs simultáneos por org; el tercero → 429 REPORT_BUSY; el lugar se libera siempre. */
class ReportConcurrencyTest {

    @Test
    void twoPerOrgAndIndependentOrgs() {
        var c = new ReportConcurrency();
        assertThat(c.tryAcquire("A")).isTrue();
        assertThat(c.tryAcquire("A")).isTrue();
        assertThat(c.tryAcquire("A")).isFalse();
        assertThat(c.tryAcquire("B")).isTrue();     // otra org no comparte el cupo
        c.release("A");
        assertThat(c.tryAcquire("A")).isTrue();
        c.release("A");
        c.release("A");
        c.release("B");
        assertThat(c.running("A")).isZero();
        c.release("A");                              // liberar de más no deja negativos
        assertThat(c.running("A")).isZero();
        assertThat(c.tryAcquire("A")).isTrue();
    }

    @Test
    void concurrentAcquiresNeverExceedTheLimit() throws Exception {
        var c = new ReportConcurrency();
        var pool = Executors.newFixedThreadPool(16);
        var start = new CountDownLatch(1);
        List<Future<Boolean>> got = new java.util.ArrayList<>();
        for (int i = 0; i < 64; i++) got.add(pool.submit(() -> { start.await(); return c.tryAcquire("A"); }));
        start.countDown();
        int ok = 0;
        for (var f : got) if (f.get(5, TimeUnit.SECONDS)) ok++;
        pool.shutdown();
        assertThat(ok).isEqualTo(ReportConcurrency.MAX_PER_ORG);
    }

    @Test
    void controllerReturns429AndReleasesOnFailure() {
        var service = mock(WorkReportService.class);
        var period = new LocalDate[]{LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-31")};
        when(service.period(anyString(), anyString())).thenReturn(period);
        when(service.orgOf("b1")).thenReturn("A");
        when(service.build(eq("b1"), any(), any(), any())).thenThrow(new IllegalStateException("falla de prueba"));
        var c = new ReportConcurrency();
        var ctrl = new WorkReportController(service, mock(ReportImages.class), c);
        var auth = new UsernamePasswordAuthenticationToken("adm", null, List.of());

        // si build/render falla, el lugar se libera (finally)
        assertThatThrownBy(() -> ctrl.pdf("b1", "2026-12-01", "2026-12-31", auth)).isInstanceOf(IllegalStateException.class);
        assertThat(c.running("A")).isZero();

        // con 2 en curso en la org, el tercero recibe 429 REPORT_BUSY sin generar nada
        c.tryAcquire("A");
        c.tryAcquire("A");
        assertThatThrownBy(() -> ctrl.pdf("b1", "2026-12-01", "2026-12-31", auth))
                .isInstanceOfSatisfying(CodedException.class, e -> {
                    assertThat(e.status().value()).isEqualTo(429);
                    assertThat(e.code()).isEqualTo("REPORT_BUSY");
                    assertThat(e.getMessage()).contains("Inténtalo de nuevo en un minuto");
                });
        verify(service, times(1)).build(any(), any(), any(), any());
    }
}
