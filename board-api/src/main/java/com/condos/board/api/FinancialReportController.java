package com.condos.board.api;

import com.condos.board.evidence.CodedException;
import com.condos.board.finance.FinancialReport;
import com.condos.board.finance.FinancialReportService;
import com.condos.board.report.FinanceReportPdf;
import com.condos.board.report.ReportConcurrency;
import com.condos.board.security.JwtAuth;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * S11-06 (CF-016, BE-11.6-2/3/5): reporte financiero mensual de UN condominio.
 * <ul>
 *   <li>Lo ven: SUPERADMIN, ADMINISTRADOR de la org del board, SUPERVISOR solo de sus condominios (alcance S7-01) y
 *       los residentes ACTIVOS del condominio (cualquiera de las personas con acceso a una unidad de ese board).</li>
 *   <li>Versión: el personal recibe la de administración (o la de residentes si pide {@code audience=residents});
 *       un residente SIEMPRE recibe la de residentes, pida lo que pida. El recorte lo hace el servidor.</li>
 *   <li>Saldo inicial: solo ADMINISTRADOR (y SUPERADMIN) lo registra o corrige; queda auditado.</li>
 * </ul>
 * El board sale de la ruta y la org del documento del board; nada del cliente decide el alcance.
 */
@RestController
@RequestMapping("/condos/api/board/boards/{boardId}")
public class FinancialReportController {

    static final String CAN_VIEW = """
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR'}) or
        @jwtAuth.isActiveResidentOfBoard(authentication, #boardId)
    """;
    static final String CAN_SET_OPENING = """
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR'})
    """;

    private final FinancialReportService reports;
    private final ReportConcurrency concurrency;
    private final JwtAuth jwtAuth;
    private final FinanceReportPdf pdf = new FinanceReportPdf();

    public FinancialReportController(FinancialReportService reports, ReportConcurrency concurrency, JwtAuth jwtAuth) {
        this.reports = reports;
        this.concurrency = concurrency;
        this.jwtAuth = jwtAuth;
    }

    /** Versión que corresponde a quien pide: el personal elige; cualquier otro (residente) → residentes. */
    String audience(Authentication auth, String boardId, String requested) {
        boolean staff = jwtAuth.isSuperadmin(auth) || jwtAuth.hasAccessToBoard(auth, boardId, List.of("ADMINISTRADOR", "SUPERVISOR"));
        if (!staff) return FinancialReport.RESIDENTS;
        return FinancialReport.RESIDENTS.equals(requested) ? FinancialReport.RESIDENTS : FinancialReport.ADMIN;
    }

    boolean canSetOpening(Authentication auth, String boardId) {
        return jwtAuth.isSuperadmin(auth) || jwtAuth.hasAccessToBoard(auth, boardId, List.of("ADMINISTRADOR"));
    }

    @GetMapping("/financial-report")
    @PreAuthorize(CAN_VIEW)
    public ResponseEntity<FinancialReport> get(@PathVariable String boardId, @RequestParam String period,
                                               @RequestParam(required = false) String audience, Authentication authentication) {
        var p = reports.period(period);
        var a = audience(authentication, boardId, audience);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reports.build(boardId, p, authentication.getName(), a, canSetOpening(authentication, boardId)));
    }

    @GetMapping("/financial-report/pdf")
    @PreAuthorize(CAN_VIEW)
    public ResponseEntity<byte[]> pdf(@PathVariable String boardId, @RequestParam String period,
                                      @RequestParam(required = false) String audience, Authentication authentication) {
        var p = reports.period(period);
        var a = audience(authentication, boardId, audience);
        // S9-02 (ARQ-54): máximo 2 PDFs simultáneos por org (compartido con el reporte de trabajo); la org sale del board.
        String orgId = reports.board(boardId).orgId;
        if (!concurrency.tryAcquire(orgId)) {
            throw new CodedException(HttpStatus.TOO_MANY_REQUESTS, "REPORT_BUSY",
                    "Ya se están generando otros reportes de tu empresa. Inténtalo de nuevo en un minuto.");
        }
        byte[] body;
        FinancialReport r;
        try {
            r = reports.build(boardId, p, authentication.getName(), a, false);
            body = pdf.render(r);
        } finally {
            concurrency.release(orgId);
        }
        String name = FinancialReportService.fileName(r.board().name(), r.period(), r.forResidents());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }

    public record OpeningBalanceRequest(BigDecimal amount, String asOf) {}

    public record OpeningBalanceResponse(BigDecimal amount, @com.fasterxml.jackson.annotation.JsonFormat(pattern = "yyyy-MM-dd") LocalDate asOf,
                                         Instant setAt) {}

    /** BE-11.6-5: registra o corrige el saldo inicial del condominio (auditado: quién, cuándo, anterior y nuevo). */
    @PutMapping("/opening-balance")
    @PreAuthorize(CAN_SET_OPENING)
    public ResponseEntity<OpeningBalanceResponse> setOpening(@PathVariable String boardId, @RequestBody OpeningBalanceRequest body,
                                                             Authentication authentication) {
        if (body == null) throw new CodedException(HttpStatus.BAD_REQUEST, "OPENING_BALANCE_INVALID", "Faltan los datos del saldo inicial.");
        var saved = reports.saveOpening(boardId, body.amount(), body.asOf(), authentication.getName());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new OpeningBalanceResponse(saved.amount(), saved.asOf(), saved.setAt()));
    }
}
