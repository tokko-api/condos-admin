package com.condos.billing.api;

import com.condos.billing.api.dto.AccountStatementResponse;
import com.condos.billing.service.AccountStatementService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/condos/api/billing")
@RequiredArgsConstructor
public class AccountStatementController {

    private final AccountStatementService statements;
    private final com.condos.billing.security.JwtAuth jwtAuth;

    /**
     * Estado de cuenta (mismos campos de siempre + {@code summary}, {@code chargesPage}, {@code paymentsPage}).
     * S3-05: {@code *Size} máx. 100 (si se pide más se recorta), {@code *Page} &lt; 0 → 400, {@code order} asc|desc
     * (por defecto asc, compatible).
     * S6-02 (ARQ-40): si quien pide no es staff de la org (o SUPERADMIN), los pagos van sin identificadores del
     * staff y con el motivo de rechazo.
     */
    @GetMapping("/account-statement")
    @PreAuthorize("""
        @jwtAuth.canAccessUnit(authentication, #orgId, #unitId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isOwnUnit(authentication, #orgId, #unitId)
    """)
    public AccountStatementResponse forUnit(@RequestParam String orgId, @RequestParam String unitId,
                                            @RequestParam(defaultValue = "0") int chargesPage,
                                            @RequestParam(defaultValue = "100") int chargesSize,
                                            @RequestParam(defaultValue = "0") int paymentsPage,
                                            @RequestParam(defaultValue = "100") int paymentsSize,
                                            @RequestParam(defaultValue = "asc") String order,
                                            org.springframework.security.core.Authentication authentication) {
        var st = statements.forUnit(orgId, unitId, chargesPage, chargesSize, paymentsPage, paymentsSize, direction(order));
        return st == null || jwtAuth.isStaffOf(authentication, orgId) ? st : st.forResident();
    }

    /** S3-05: solo el resumen (lo consume el Inicio del condómino). Mismos permisos. */
    @GetMapping("/account-statement/summary")
    @PreAuthorize("""
        @jwtAuth.canAccessUnit(authentication, #orgId, #unitId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isOwnUnit(authentication, #orgId, #unitId)
    """)
    public AccountStatementResponse.Summary summary(@RequestParam String orgId, @RequestParam String unitId) {
        return statements.summary(orgId, unitId);
    }

    @GetMapping(value = "/account-statement/export/csv", produces = "text/csv; charset=UTF-8")
    @PreAuthorize("""
        @jwtAuth.canAccessUnit(authentication, #orgId, #unitId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isOwnUnit(authentication, #orgId, #unitId)
    """)
    public ResponseEntity<ByteArrayResource> exportCsv(@RequestParam String orgId, @RequestParam String unitId) {
        byte[] bytes = statements.toCsv(orgId, unitId).getBytes(StandardCharsets.UTF_8);
        String filename = ("estado-cuenta-" + unitId + ".csv").replaceAll("[^A-Za-z0-9._-]", "_");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                .contentType(MediaType.parseMediaType("text/csv"))
                .contentLength(bytes.length)
                .body(new ByteArrayResource(bytes));
    }

    static Sort.Direction direction(String order) {
        if ("asc".equalsIgnoreCase(order)) return Sort.Direction.ASC;
        if ("desc".equalsIgnoreCase(order)) return Sort.Direction.DESC;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "order debe ser asc o desc");
    }
}
