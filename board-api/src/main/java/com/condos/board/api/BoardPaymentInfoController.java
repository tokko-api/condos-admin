package com.condos.board.api;

import com.condos.board.payment.PaymentInfoRequest;
import com.condos.board.payment.PaymentInfoResponse;
import com.condos.board.payment.PaymentInfoService;
import com.condos.board.payment.PaymentInfoValidationException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * S3-04 (D8 = a): datos de pago por condominio.
 * <ul>
 *   <li>PUT: solo ADMINISTRADOR de la org del board (resuelta desde el board, nunca del body) o SUPERADMIN.
 *       403 para SUPERVISOR, OPERATIVO, CONDOMINO y otras orgs. Es la ÚNICA ruta que escribe paymentInfo.</li>
 *   <li>GET: staff de la org, residente ACTIVO de ese board o SUPERADMIN. Board ajeno o inexistente → 403.</li>
 * </ul>
 */
@RestController
@RequestMapping("/condos/api/board")
public class BoardPaymentInfoController {

    private final PaymentInfoService service;
    private final com.condos.board.security.JwtAuth jwtAuth;

    public BoardPaymentInfoController(PaymentInfoService service, com.condos.board.security.JwtAuth jwtAuth) {
        this.service = service;
        this.jwtAuth = jwtAuth;
    }

    @GetMapping("/boards/{id}/payment-info")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #id, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isActiveResidentOfBoard(authentication, #id)
    """)
    public PaymentInfoResponse get(@PathVariable String id, Authentication authentication) {
        return service.get(authentication, id);
    }

    @PutMapping("/boards/{id}/payment-info")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasAccessToBoard(authentication, #id, {'ADMINISTRADOR'})
    """)
    public PaymentInfoResponse put(@PathVariable String id, @RequestBody PaymentInfoRequest req,
                                   Authentication authentication, HttpServletRequest http) {
        return service.put(authentication, id, req, requestId(http.getHeader("X-Request-Id")), clientIp(http));
    }

    /** S3-SEC-02: aviso en el panel del administrador cuando cambian los datos de pago (últimos 7 días). */
    @GetMapping("/payment-info/recent-changes")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public java.util.List<PaymentInfoService.RecentChange> recentChanges(@RequestParam String orgId,
                                                                        Authentication authentication) {
        // S7-01 (ARQ-39b): un SUPERVISOR solo ve avisos de sus condominios.
        var scope = jwtAuth.supervisorBoardScope(authentication, orgId);
        return service.recentChanges(orgId).stream()
                .filter(c -> scope == null || scope.contains(c.boardId())).toList();
    }

    @ExceptionHandler(PaymentInfoValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> onInvalid(PaymentInfoValidationException ex) {
        return Map.of("message", ex.getMessage(), "field", ex.field());
    }

    static String requestId(String header) {
        return header != null && header.matches("[A-Za-z0-9._-]{1,64}") ? header : UUID.randomUUID().toString();
    }

    /** IP según Traefik (X-Forwarded-For lo escribe el borde); solo para auditoría, acotada. */
    static String clientIp(HttpServletRequest http) {
        String xff = http.getHeader("X-Forwarded-For");
        String ip = xff != null && !xff.isBlank() ? xff.split(",")[0].trim() : http.getRemoteAddr();
        return ip == null ? null : ip.replaceAll("[^0-9A-Fa-f.:]", "").substring(0, Math.min(45, ip.replaceAll("[^0-9A-Fa-f.:]", "").length()));
    }
}
