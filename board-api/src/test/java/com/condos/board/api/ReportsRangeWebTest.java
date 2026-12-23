package com.condos.board.api;

import com.condos.board.evidence.CodedExceptionHandler;
import com.condos.board.security.JwtAuth;
import com.condos.board.service.BoardReportsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * S9-REV-02: {@code /board/reports} y {@code /export/*} validan {@code from ≤ to} y un rango de hasta 366 días
 * → 400 {@code RANGE_INVALID} con mensaje en español, sin llegar al servicio (los bucles por día no se ejecutan).
 * La autorización (@PreAuthorize) la cubre {@link ReportsSecurityTest}; aquí solo la validación HTTP.
 */
class ReportsRangeWebTest {

    static final String BASE = "/condos/api/board/reports";

    BoardReportsService svc;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        svc = mock(BoardReportsService.class);
        when(svc.buildCsv(any(), any(), any(), any())).thenReturn("x");
        mvc = MockMvcBuilders.standaloneSetup(new ReportsController(svc, mock(JwtAuth.class)))
                .setControllerAdvice(new CodedExceptionHandler())
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/export/csv"})
    void toBeforeFromIs400(String path) throws Exception {
        mvc.perform(get(BASE + path).param("orgId", "A").param("from", "2026-12-31").param("to", "2026-12-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RANGE_INVALID"))
                .andExpect(jsonPath("$.message").value("La fecha final debe ser igual o posterior a la inicial"));
        verifyNoInteractions(svc);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/export/csv"})
    void hugeRangeIs400(String path) throws Exception {
        mvc.perform(get(BASE + path).param("orgId", "A").param("from", "0001-01-01").param("to", "9999-12-31"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RANGE_INVALID"))
                .andExpect(jsonPath("$.message").value("Elige un periodo de hasta 366 días"));
        // 367 días: justo por encima del tope.
        mvc.perform(get(BASE + path).param("orgId", "A").param("from", "2026-01-01").param("to", "2027-01-03"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RANGE_INVALID"));
        verifyNoInteractions(svc);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/export/csv"})
    void rangeUpTo366DaysAndSingleDayAreAccepted(String path) throws Exception {
        mvc.perform(get(BASE + path).param("orgId", "A").param("from", "2026-01-01").param("to", "2027-01-02"))
                .andExpect(status().isOk());
        mvc.perform(get(BASE + path).param("orgId", "A").param("from", "2026-12-01").param("to", "2026-12-01"))
                .andExpect(status().isOk());
    }

    /** S11-05 (ARQ-62): las exportaciones XLSX/PDF del servidor ya no existen (ninguna pantalla las usaba) → 404. */
    @ParameterizedTest
    @ValueSource(strings = {"/export/xlsx", "/export/pdf"})
    void xlsxAndPdfExportsAreGone(String path) throws Exception {
        mvc.perform(get(BASE + path).param("orgId", "A").param("from", "2026-12-01").param("to", "2026-12-31"))
                .andExpect(status().isNotFound());
        verifyNoInteractions(svc);
    }
}
