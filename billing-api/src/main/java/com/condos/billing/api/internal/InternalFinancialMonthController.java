package com.condos.billing.api.internal;

import com.condos.billing.stats.FinancialMonthService;
import com.condos.shared.dto.FinancialMonth;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.regex.Pattern;

/**
 * S11-06 (BE-11.6-1): cifras del reporte financiero de un condominio para board-api. INTERNO: Traefik no enruta
 * {@code /internal}; {@code InternalSecretFilter} exige {@code X-Internal-Secret = INTERNAL_BILLING_BOARD_SECRET} (tiempo
 * constante) y solo ese par entra aquí. board-api ya autorizó al usuario y manda el {@code orgId} del documento del
 * board (nunca del cliente); aquí todo se filtra primero por {@code {orgId, boardId}}.
 */
@RestController
@RequestMapping("/internal/billing/boards")
public class InternalFinancialMonthController {

    public static final String PEER = "INTERNAL_BILLING_BOARD_SECRET";
    static final Pattern OBJECT_ID = Pattern.compile("^[0-9a-fA-F]{24}$");

    private final FinancialMonthService service;

    public InternalFinancialMonthController(FinancialMonthService service) {
        this.service = service;
    }

    @GetMapping("/{boardId}/financial-month")
    @PreAuthorize("hasAuthority('INTERNAL_PEER:" + PEER + "')")
    public ResponseEntity<FinancialMonth> financialMonth(@PathVariable String boardId, @RequestParam String orgId,
                                                        @RequestParam String period,
                                                        @RequestParam(required = false) String fundFrom) {
        if (!OBJECT_ID.matcher(boardId).matches() || !OBJECT_ID.matcher(orgId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "id inválido");
        }
        var p = service.period(period);
        LocalDate from = null;
        if (fundFrom != null && !fundFrom.isBlank()) {
            try {
                from = LocalDate.parse(fundFrom);
            } catch (Exception ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "fundFrom inválido");
            }
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.build(orgId, boardId, p, from));
    }
}
