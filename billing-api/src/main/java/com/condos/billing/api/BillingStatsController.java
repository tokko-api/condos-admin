package com.condos.billing.api;

import com.condos.billing.api.dto.BillingSummaryRes;
import com.condos.billing.api.dto.BoardCollectionRes;
import com.condos.billing.api.dto.BoardExpenseRes;
import com.condos.billing.api.dto.ExpenseCategoryBreakdownRes;
import com.condos.billing.stats.BillingStatsService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/condos/api/billing/stats")
@RequiredArgsConstructor
public class BillingStatsController {

    private final BillingStatsService stats;
    private final com.condos.billing.security.JwtAuth jwtAuth;

    /**
     * Cobranza del mes agrupada por condominio (boardId).
     * `period` es opcional, formato "yyyy-MM" (ej. "2026-08"); si se omite,
     * se usa el mes actual (UTC). El nombre del condominio se resuelve en
     * el frontend contra la lista de boards que ya tiene cargada.
     */
    @GetMapping("/collection-by-board")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public List<BoardCollectionRes> collectionByBoard(
            @RequestParam String orgId,
            @RequestParam(required = false) String period,
            org.springframework.security.core.Authentication authentication) {
        // S7-01 (ARQ-39b): un SUPERVISOR solo ve los condominios que tiene asignados.
        java.util.Set<String> scope = jwtAuth.boardScope(authentication, orgId);
        return stats.collectionByBoard(orgId, period).stream()
                .filter(r -> scope == null || scope.contains(r.boardId())).toList();
    }

    /**
     * S5-01 (S3-08): resumen de cobranza de la org (recaudado, por cobrar, morosidad, por conciliar y por
     * condominio). Solo staff ADMINISTRADOR/SUPERVISOR de esa org (o SUPERADMIN): 403 para OPERATIVO,
     * CONDOMINO y otra org. {@code period} "yyyy-MM" (400 si no cumple); si falta, mes actual en CDMX.
     * S6-01 (ARQ-39): un SUPERVISOR solo ve los condominios que tiene asignados (resueltos en el servidor);
     * ADMINISTRADOR y SUPERADMIN ven toda la org.
     */
    @GetMapping("/summary")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public BillingSummaryRes summary(
            @RequestParam String orgId,
            @RequestParam(required = false) String period,
            org.springframework.security.core.Authentication authentication) {
        java.util.Set<String> scope = jwtAuth.boardScope(authentication, orgId);
        return scope == null ? stats.summary(orgId, period) : stats.summary(orgId, period, scope);
    }

    /**
     * Cobranza del mes de UNA colonia (boardId), para que un condómino pueda
     * ver el dato de su propia colonia sin exponerle la cobranza de otras
     * colonias de la organización (a diferencia de collection-by-board, que
     * es una vista administrativa de toda la organización).
     */
    @GetMapping("/collection-by-board/mine")
    @PreAuthorize("""
        @jwtAuth.canAccessBoard(authentication, #orgId, #boardId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'}) or
        @jwtAuth.isResidentOfBoard(authentication, #orgId, #boardId)
    """)
    public BoardCollectionRes collectionForMyBoard(
            @RequestParam String orgId,
            @RequestParam String boardId,
            @RequestParam(required = false) String period) {
        return stats.collectionByBoard(orgId, period).stream()
                .filter(r -> boardId.equals(r.boardId()))
                .findFirst()
                .orElse(new BoardCollectionRes(boardId, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, 0.0));
    }

    /**
     * Egresos del mes agrupados por condominio (boardId). Mismo formato de
     * `period` que collection-by-board.
     */
    @GetMapping("/expenses-by-board")
    @PreAuthorize("""
        @jwtAuth.isSuperadmin(authentication) or
        @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})
    """)
    public List<BoardExpenseRes> expensesByBoard(
            @RequestParam String orgId,
            @RequestParam(required = false) String period,
            org.springframework.security.core.Authentication authentication) {
        java.util.Set<String> scope = jwtAuth.boardScope(authentication, orgId); // S7-01
        return stats.expensesByBoard(orgId, period).stream()
                .filter(r -> scope == null || scope.contains(r.boardId())).toList();
    }

    /** Desglose de egresos por categoría para una colonia (boardId) en un periodo. */
    @GetMapping("/expenses-by-category")
    @PreAuthorize("""
        (#boardId == null and (@jwtAuth.isSuperadmin(authentication) or
            @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'}))) or
        (#boardId != null and @jwtAuth.canAccessBoard(authentication, #orgId, #boardId, {'ADMINISTRADOR','SUPERVISOR'}))
    """)
    public List<ExpenseCategoryBreakdownRes> expensesByCategory(
            @RequestParam String orgId,
            @RequestParam(required = false) String boardId,
            @RequestParam(required = false) String period,
            org.springframework.security.core.Authentication authentication) {
        // S7-01: sin boardId, un SUPERVISOR suma solo sus condominios (con boardId ya lo valida canAccessBoard).
        java.util.Set<String> scope = boardId == null ? jwtAuth.boardScope(authentication, orgId) : null;
        return stats.expensesByCategory(orgId, boardId, period, scope);
    }
}
