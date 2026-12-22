package com.condos.board.api;

import com.condos.board.evidence.CodedException;
import com.condos.board.report.ReportConcurrency;
import com.condos.board.report.ReportImages;
import com.condos.board.report.WorkReport;
import com.condos.board.report.WorkReportPdf;
import com.condos.board.report.WorkReportService;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;

/**
 * S8-03 (BE-8.5 / BE-8.6): reporte de trabajo de UN condominio para el comité. ADMINISTRADOR de la org, SUPERVISOR
 * solo de sus condominios (alcance S7-01, resuelto en el servidor) y SUPERADMIN. El board sale de la ruta y la org del
 * documento del board; nada del cliente decide el alcance.
 */
@RestController
@RequestMapping("/condos/api/board/boards/{boardId}/work-report")
public class WorkReportController {

    static final String CAN_REPORT = """
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #boardId, {'ADMINISTRADOR','SUPERVISOR'})
    """;

    private final WorkReportService reports;
    private final ReportImages images;
    private final ReportConcurrency concurrency;
    private final WorkReportPdf pdf = new WorkReportPdf();

    public WorkReportController(WorkReportService reports, ReportImages images, ReportConcurrency concurrency) {
        this.reports = reports;
        this.images = images;
        this.concurrency = concurrency;
    }

    @GetMapping
    @PreAuthorize(CAN_REPORT)
    public ResponseEntity<WorkReport> get(@PathVariable String boardId, @RequestParam String from, @RequestParam String to,
                                          Authentication authentication) {
        var p = reports.period(from, to);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reports.build(boardId, p[0], p[1], authentication.getName()));
    }

    @GetMapping("/pdf")
    @PreAuthorize(CAN_REPORT)
    public ResponseEntity<byte[]> pdf(@PathVariable String boardId, @RequestParam String from, @RequestParam String to,
                                      Authentication authentication) {
        var p = reports.period(from, to);
        // S9-02 (ARQ-54): máximo 2 PDFs simultáneos por org; el org sale del board (servidor), no del cliente.
        String orgId = reports.orgOf(boardId);
        if (!concurrency.tryAcquire(orgId)) {
            throw new CodedException(HttpStatus.TOO_MANY_REQUESTS, "REPORT_BUSY",
                    "Ya se están generando otros reportes de tu empresa. Inténtalo de nuevo en un minuto.");
        }
        byte[] body;
        WorkReport r;
        try {
            r = reports.build(boardId, p[0], p[1], authentication.getName());
            body = pdf.render(r, images::load);
        } finally {
            concurrency.release(orgId);
        }
        String name = WorkReportService.fileName(r.board().name(), r.from(), r.to());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }
}
