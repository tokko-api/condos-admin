package com.condos.billing.security;

import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.service.BoardApiClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.*;

@Slf4j
@Component("jwtAuth")
public class JwtAuth {

    private final FeeScheduleRepository schedules;
    private final ChargeRepository charges;
    private final PaymentRepository payments;
    private final ExpenseRepository expenses;
    private final BoardApiClient boardApi;

    public JwtAuth(FeeScheduleRepository schedules, ChargeRepository charges, PaymentRepository payments,
                    ExpenseRepository expenses, BoardApiClient boardApi) {
        this.schedules = schedules;
        this.charges = charges;
        this.payments = payments;
        this.expenses = expenses;
        this.boardApi = boardApi;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> claims(Authentication auth) {
        // billing-api siempre coloca un Map en auth.getDetails() (ver JwtAuthFilter);
        // no usamos Spring's JwtAuthenticationToken/oauth2-resource-server aquí.
        Object details = auth != null ? auth.getDetails() : null;
        if (details instanceof Map<?, ?> map) {
            Map<String, Object> out = new HashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Collections.emptyMap();
    }

    public boolean isSuperadmin(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return false;
        var c = claims(auth);

        Object roles = c.get("roles");
        if (roles instanceof Collection<?> col) {
            for (Object r : col) {
                if ("SUPERADMIN".equals(String.valueOf(r))) return true;
            }
        }
        Object orgs = c.get("orgs");
        if (orgs instanceof Collection<?> col) {
            for (Object o : col) {
                if (o instanceof Map<?, ?> m && "SUPERADMIN".equals(String.valueOf(m.get("role")))) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean hasRoleInOrg(Authentication auth, String orgId, Collection<String> rolesReq) {
        if (auth == null || !auth.isAuthenticated()) return false;
        var c = claims(auth);
        Object orgs = c.get("orgs");
        if (!(orgs instanceof Collection<?> col)) return false;

        for (Object o : col) {
            if (o instanceof Map<?, ?> m) {
                String oid = String.valueOf(m.get("orgId"));
                String role = String.valueOf(m.get("role"));
                if (Objects.equals(orgId, oid) && rolesReq.contains(role)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de esta configuración de cuota? */
    public boolean hasAccessToSchedule(Authentication auth, String scheduleId, Collection<String> rolesReq) {
        if (scheduleId == null) return false;
        var s = schedules.findById(scheduleId).orElse(null);
        if (s == null) return false;
        return hasRoleInOrg(auth, s.getOrgId(), rolesReq)
                && boardInSupervisorScope(auth, s.getOrgId(), s.getBoardId(), rolesReq);
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de este cargo? */
    public boolean hasAccessToCharge(Authentication auth, String chargeId, Collection<String> rolesReq) {
        if (chargeId == null) return false;
        var c = charges.findById(chargeId).orElse(null);
        if (c == null) return false;
        return hasRoleInOrg(auth, c.getOrgId(), rolesReq)
                && boardInSupervisorScope(auth, c.getOrgId(), c.getBoardId(), rolesReq);
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de este pago? */
    public boolean hasAccessToPayment(Authentication auth, String paymentId, Collection<String> rolesReq) {
        if (paymentId == null) return false;
        var p = payments.findById(paymentId).orElse(null);
        if (p == null) return false;
        return hasRoleInOrg(auth, p.getOrgId(), rolesReq)
                && boardInSupervisorScope(auth, p.getOrgId(), p.getBoardId(), rolesReq);
    }

    /** ¿Tiene alguno de los roles requeridos en el org dueño de este egreso? */
    public boolean hasAccessToExpense(Authentication auth, String expenseId, Collection<String> rolesReq) {
        if (expenseId == null) return false;
        var e = expenses.findById(expenseId).orElse(null);
        if (e == null) return false;
        return hasRoleInOrg(auth, e.getOrgId(), rolesReq)
                && boardInSupervisorScope(auth, e.getOrgId(), e.getBoardId(), rolesReq);
    }

    // ===================== S1-04: pertenencia board/unidad ↔ org =====================
    //
    // El parámetro orgId del request solo es un "selector" de organización y
    // NUNCA se confía en él:
    //  (a) debe venir en las orgs del JWT con el rol requerido (o ser SUPERADMIN);
    //  (b) el boardId/unitId se resuelve en board-api y su orgId debe ser igual;
    //  (c) por (b), lo que se persiste con ese orgId es el orgId real del recurso.
    // Fail-closed: si board-api responde 403/404, no responde o se agota el
    // timeout → false (403). El token nunca se loguea.

    /** ¿Rol requerido en orgId y el board pertenece a orgId? */
    public boolean canAccessBoard(Authentication auth, String orgId, String boardId, Collection<String> rolesReq) {
        if (orgId == null || boardId == null) return false;
        if (!isSuperadmin(auth) && !hasRoleInOrg(auth, orgId, rolesReq)) return false;
        String token = token(auth);
        if (token == null) return false;
        try {
            var board = boardApi.getBoard(boardId, token);
            if (board == null || !orgId.equals(board.orgId())) return false;
            // S7-01 (ARQ-39b): un SUPERVISOR solo entra a los boards que tiene asignados.
            return !isSupervisorScoped(auth, orgId, rolesReq) || auth.getName().equals(board.supervisorUserId());
        } catch (Exception e) {
            log.warn("No se pudo validar boardId={} contra board-api ({}); se niega el acceso",
                    boardId, e.getClass().getSimpleName());
            if (isSupervisorScoped(auth, orgId, rolesReq)) throw boardApiUnavailable();
            return false;
        }
    }

    /** ¿Rol requerido en orgId y la unidad pertenece a orgId? */
    public boolean canAccessUnit(Authentication auth, String orgId, String unitId, Collection<String> rolesReq) {
        if (orgId == null || unitId == null) return false;
        if (!isSuperadmin(auth) && !hasRoleInOrg(auth, orgId, rolesReq)) return false;
        var unit = resolveUnit(auth, unitId);
        return unit != null && orgId.equals(unit.orgId())
                && boardInSupervisorScope(auth, orgId, unit.boardId(), rolesReq);
    }

    /**
     * ¿Es una de las personas con acceso a esta unidad (S10-03)? Resuelve la unidad en
     * board-api reenviando el token del propio usuario (misma limitación de
     * auth servicio-a-servicio documentada en BoardApiClient).
     */
    public boolean isOwnUnit(Authentication auth, String unitId) {
        if (unitId == null || auth == null || !auth.isAuthenticated()) return false;
        var unit = resolveUnit(auth, unitId);
        return unit != null && unit.hasResident(auth.getName()); // S10-03: cualquiera de las personas con acceso
    }

    /** S1-04: residente de la unidad Y la unidad pertenece a orgId (el orgId del request no se confía). */
    public boolean isOwnUnit(Authentication auth, String orgId, String unitId) {
        if (orgId == null || unitId == null || auth == null || !auth.isAuthenticated()) return false;
        var unit = resolveUnit(auth, unitId);
        return unit != null && unit.hasResident(auth.getName()) && orgId.equals(unit.orgId());
    }

    /**
     * ¿Es residente (condómino con unidad asignada) de este board/colonia?
     * S1-04: usa GET /units/mine de board-api (un CONDOMINO ya no puede listar
     * /boards/{id}/units con method security activa).
     */
    public boolean isResidentOfBoard(Authentication auth, String boardId) {
        return isResidentOfBoard(auth, null, boardId);
    }

    /** Igual que el anterior y, si orgId no es null, exige que la unidad sea de esa org. */
    public boolean isResidentOfBoard(Authentication auth, String orgId, String boardId) {
        if (boardId == null || auth == null || !auth.isAuthenticated()) return false;
        String token = token(auth);
        if (token == null) return false;
        try {
            var mine = boardApi.listMyUnits(token);
            return mine != null && mine.stream().anyMatch(u ->
                    boardId.equals(u.boardId())
                            && u.hasResident(auth.getName())
                            && (orgId == null || orgId.equals(u.orgId())));
        } catch (Exception e) {
            log.warn("No se pudo resolver /units/mine en board-api ({}); se niega el acceso",
                    e.getClass().getSimpleName());
            return false;
        }
    }

    /** S6-02 (ARQ-40): ¿SUPERADMIN o staff (ADMINISTRADOR/SUPERVISOR/OPERATIVO) de esa org? */
    public boolean isStaffOf(Authentication auth, String orgId) {
        return isSuperadmin(auth) || hasRoleInOrg(auth, orgId, List.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO"));
    }

    // ===================== S6-01 (ARQ-39): alcance del SUPERVISOR =====================

    /**
     * Boards que puede ver en agregados de la org quien ya pasó el @PreAuthorize de staff.
     * {@code null} = toda la org (SUPERADMIN o ADMINISTRADOR de esa org). Para un SUPERVISOR: los boards de la
     * org cuyo {@code supervisorUserId} es su {@code sub}, resueltos en board-api (nunca del cliente).
     * Cualquier otro caso → conjunto vacío. Fail-closed: si board-api falla → 503, nunca la org completa.
     */
    public Set<String> boardScope(Authentication auth, String orgId) {
        if (isSuperadmin(auth) || hasRoleInOrg(auth, orgId, List.of("ADMINISTRADOR"))) return null;
        if (!hasRoleInOrg(auth, orgId, List.of("SUPERVISOR"))) return Set.of();
        String token = token(auth);
        if (token == null) return Set.of();
        List<BoardApiClient.BoardListRef> boards;
        try {
            boards = boardApi.listBoards(orgId, token);
        } catch (Exception e) {
            log.warn("No se pudieron resolver los boards del supervisor en board-api ({}); se niega el acceso",
                    e.getClass().getSimpleName());
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "board-api no disponible para resolver los condominios del supervisor");
        }
        Set<String> out = new TreeSet<>();
        if (boards != null) {
            for (var b : boards) {
                if (b.id() != null && orgId.equals(b.orgId()) && auth.getName().equals(b.supervisorUserId())) {
                    out.add(b.id());
                }
            }
        }
        return out;
    }

    // ===================== S7-01 (ARQ-39b): una sola regla para el SUPERVISOR =====================

    /**
     * ¿El acceso a esta org se lo da SOLO el rol SUPERVISOR? (no es SUPERADMIN, tiene SUPERVISOR en la org, el
     * endpoint admite SUPERVISOR y no tiene otro de los roles admitidos). En ese caso aplica el alcance por board.
     */
    public boolean isSupervisorScoped(Authentication auth, String orgId, Collection<String> rolesReq) {
        if (auth == null || isSuperadmin(auth) || rolesReq == null || !rolesReq.contains("SUPERVISOR")) return false;
        if (!hasRoleInOrg(auth, orgId, List.of("SUPERVISOR"))) return false;
        var others = new ArrayList<>(rolesReq);
        others.remove("SUPERVISOR");
        return others.isEmpty() || !hasRoleInOrg(auth, orgId, others);
    }

    /**
     * true si no aplica el alcance del supervisor; si aplica, el board debe estar asignado al {@code sub}
     * (resuelto en board-api con GET /boards/{id}). Board inexistente o ajeno → false (403). board-api caído →
     * 503 (fail-closed, nunca la org completa).
     */
    public boolean boardInSupervisorScope(Authentication auth, String orgId, String boardId, Collection<String> rolesReq) {
        if (!isSupervisorScoped(auth, orgId, rolesReq)) return true;
        if (boardId == null) return false;
        String token = token(auth);
        if (token == null) return false;
        BoardApiClient.BoardRef board;
        try {
            board = boardApi.getBoard(boardId, token);
        } catch (Exception e) {
            log.warn("No se pudo resolver el board del supervisor en board-api ({}); se niega el acceso",
                    e.getClass().getSimpleName());
            throw boardApiUnavailable();
        }
        return board != null && orgId.equals(board.orgId()) && auth.getName().equals(board.supervisorUserId());
    }

    private static org.springframework.web.server.ResponseStatusException boardApiUnavailable() {
        return new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "board-api no disponible para resolver los condominios del supervisor");
    }

    private BoardApiClient.UnitRef resolveUnit(Authentication auth, String unitId) {
        String token = token(auth);
        if (token == null) return null;
        try {
            return boardApi.getUnit(unitId, token);
        } catch (Exception e) {
            log.warn("No se pudo validar unitId={} contra board-api ({}); se niega el acceso",
                    unitId, e.getClass().getSimpleName());
            return null;
        }
    }

    private String token(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return null;
        Object token = claims(auth).get("token");
        return (token instanceof String t && !t.isBlank()) ? t : null;
    }
}
