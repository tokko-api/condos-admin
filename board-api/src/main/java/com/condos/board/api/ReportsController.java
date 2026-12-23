package com.condos.board.api;

import com.condos.board.api.dto.BoardReportRes;
import com.condos.board.evidence.CodedException;
import com.condos.board.service.BoardReportsService;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

@RestController
@RequestMapping("/condos/api/board/reports")
public class ReportsController {

    /**
     * S3-12 (SEC-10): el orgId del request es solo un selector; se exige ADMINISTRADOR o SUPERVISOR en esa org
     * del JWT (o SUPERADMIN). Ninguna pantalla de OPERATIVO/CONDOMINO usa estos endpoints.
     */
    static final String STAFF_REPORTS =
            "@jwtAuth.isSuperadmin(authentication) or @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})";

    private final BoardReportsService svc;
    private final com.condos.board.security.JwtAuth jwtAuth;

    public ReportsController(BoardReportsService svc, com.condos.board.security.JwtAuth jwtAuth) {
        this.svc = svc;
        this.jwtAuth = jwtAuth;
    }

    /* ===================== OVERVIEW ===================== */
    @PreAuthorize(STAFF_REPORTS)
    @GetMapping
    public BoardReportRes get(
            @RequestParam String orgId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            org.springframework.security.core.Authentication authentication
    ) {
        validateRange(from, to); // S9-REV-02
        var scope = jwtAuth.supervisorBoardScope(authentication, orgId); // S7-01
        return svc.buildReport(orgId, from, to, scope);
    }

    /* ===================== EXPORTS ===================== */

    @PreAuthorize(STAFF_REPORTS)
    @GetMapping(value = "/export/csv", produces = "text/csv; charset=UTF-8")
    public ResponseEntity<ByteArrayResource> exportCsv(
            @RequestParam String orgId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            org.springframework.security.core.Authentication authentication
    ) {
        validateRange(from, to); // S9-REV-02
        var scope = jwtAuth.supervisorBoardScope(authentication, orgId); // S7-01
        byte[] bytes = svc.buildCsv(orgId, from, to, scope).getBytes(StandardCharsets.UTF_8);
        // S9-05 (BE-9.5-3): nombre en español y sin ids.
        return attachment(bytes, "text/csv; charset=UTF-8", "trabajo-" + java.time.YearMonth.from(from) + ".csv");
    }

    // S11-05 (ARQ-62): /export/xlsx y /export/pdf eliminados (sin uso en el frontend; marca vieja e ids). → 404.

    /* ===================== Helpers ===================== */

    /** S9-REV-02: tope del rango (los bucles por día y el JSON crecen con él). La pantalla siempre manda un mes. */
    static final long MAX_RANGE_DAYS = 366;

    /** {@code from ≤ to} y {@code to − from ≤ 366 días}; si no, 400 {@code RANGE_INVALID} con mensaje en español. */
    static void validateRange(LocalDate from, LocalDate to) {
        if (to.isBefore(from)) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "RANGE_INVALID",
                    "La fecha final debe ser igual o posterior a la inicial");
        }
        if (ChronoUnit.DAYS.between(from, to) > MAX_RANGE_DAYS) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "RANGE_INVALID", "Elige un periodo de hasta 366 días");
        }
    }

    private static ResponseEntity<ByteArrayResource> attachment(byte[] bytes, String contentType, String filename) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header(HttpHeaders.EXPIRES, "0")
                .contentType(MediaType.parseMediaType(contentType))
                .contentLength(bytes.length)
                .body(new ByteArrayResource(bytes));
    }
}