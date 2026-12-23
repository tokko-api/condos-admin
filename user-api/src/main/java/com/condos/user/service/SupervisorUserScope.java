package com.condos.user.service;

import com.condos.user.api.Dtos.UserSummary;
import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import com.condos.user.security.JwtAuth;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

/**
 * S7-05 (S7-REV-03 / ARQ-39c, P0 "el supervisor solo ve lo suyo"): en user-api, un SUPERVISOR (sin otro rol de
 * staff en esa org) ve al staff de su org (ADMINISTRADOR/SUPERVISOR/OPERATIVO: lo necesitan los selectores de
 * responsables de tareas e incidencias) y SOLO a los CONDOMINO con acceso a una unidad ({@code Unit.residentUserIds}, S10-03) en los
 * condominios que supervisa, resueltos en el servidor vía board-api (503 si no responde). ADMINISTRADOR, OPERATIVO y
 * SUPERADMIN sin cambios.
 */
@Component
public class SupervisorUserScope {

    private static final Set<String> STAFF = Set.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");

    private final JwtAuth jwtAuth;
    private final BoardScopeClient boards;
    private final UserProfileRepository users;

    public SupervisorUserScope(JwtAuth jwtAuth, BoardScopeClient boards, UserProfileRepository users) {
        this.jwtAuth = jwtAuth;
        this.boards = boards;
        this.users = users;
    }

    /** ¿En esta org el único rol de staff que tiene es SUPERVISOR? (SUPERADMIN nunca.) */
    public boolean isScoped(Authentication auth, String orgId) {
        if (auth == null || orgId == null || jwtAuth.isSuperadmin(auth)) return false;
        return jwtAuth.hasRoleInOrg(auth, orgId, List.of("SUPERVISOR"))
                && !jwtAuth.hasRoleInOrg(auth, orgId, List.of("ADMINISTRADOR", "OPERATIVO"));
    }

    /** {@code GET /users?orgId}: quita los CONDOMINO de condominios que el supervisor no supervisa. */
    public List<UserSummary> filter(Authentication auth, String orgId, List<UserSummary> list) {
        if (!isScoped(auth, orgId) || list == null) return list;
        if (list.stream().noneMatch(u -> !isStaffIn(u, orgId))) return list; // sin condóminos: no hace falta board-api
        Set<String> residents = boards.residentUserIdsOfSupervisedBoards(orgId, auth.getName(), bearer());
        return list.stream().filter(u -> isStaffIn(u, orgId) || residents.contains(u.id())).toList();
    }

    /**
     * {@code GET /users/{id}} (tras {@code canViewUser}): si el acceso al objetivo solo se lo da ser SUPERVISOR en
     * orgs donde el objetivo es CONDOMINO, el condómino debe tener unidad en sus condominios; si no → 403.
     */
    public void checkCanView(Authentication auth, String targetUserId) {
        if (auth == null || targetUserId == null || jwtAuth.isSuperadmin(auth)
                || targetUserId.equals(auth.getName())) return;
        UserProfile target = users.findById(targetUserId).orElse(null);
        if (target == null || target.getOrgAssignments() == null) return; // el servicio responde 404
        boolean scopedCondomino = false;
        for (UserProfile.OrgAssignment a : target.getOrgAssignments()) {
            if (a.getOrgId() == null || a.getRole() == null) continue;
            String org = a.getOrgId().toHexString();
            if (!jwtAuth.hasRoleInOrg(auth, org, STAFF)) continue;
            // staff de la org con acceso completo, u objetivo de staff: visible
            if (!isScoped(auth, org) || a.getRole() != UserRole.CONDOMINO) return;
            if (boards.residentUserIdsOfSupervisedBoards(org, auth.getName(), bearer()).contains(targetUserId)) return;
            scopedCondomino = true;
        }
        if (scopedCondomino) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private static boolean isStaffIn(UserSummary u, String orgId) {
        if (u.orgs() == null) return false;
        return u.orgs().stream().anyMatch(o -> orgId.equalsIgnoreCase(o.orgId()) && STAFF.contains(o.role()));
    }

    /** Token del propio usuario (Authorization de la petición en curso), para llamar a board-api en su nombre. */
    static String bearer() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) return null;
        String h = attrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        return h != null && h.startsWith("Bearer ") ? h.substring(7) : null;
    }

}
