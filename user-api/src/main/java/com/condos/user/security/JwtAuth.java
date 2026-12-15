package com.condos.user.security;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.*;

@Component("jwtAuth")
public class JwtAuth {

    private static final Set<String> STAFF_ROLES = Set.of("ADMINISTRADOR", "SUPERVISOR", "OPERATIVO");

    private final UserProfileRepository users;

    public JwtAuth(UserProfileRepository users) {
        this.users = users;
    }

    public boolean isSuperadmin(Authentication auth) {
        if (auth == null) return false;
        // por authorities
        if (auth.getAuthorities() != null &&
                auth.getAuthorities().stream()
                        .anyMatch(a -> "ROLE_SUPERADMIN".equalsIgnoreCase(a.getAuthority()))) {
            return true;
        }
        // por orgs en details (tu lógica actual)
        for (Map<String, String> m : orgs(auth)) {
            if ("SUPERADMIN".equalsIgnoreCase(m.get("role"))) return true;
        }
        return false;
    }

    public boolean hasRoleInOrg(Authentication auth, String orgId, Collection<String> allowed) {
        if (orgId == null || allowed == null || allowed.isEmpty()) return false;
        for (Map<String, String> m : orgs(auth)) {
            if (orgId.equals(m.get("orgId")) && allowed.contains(m.get("role"))) return true;
        }
        return false;
    }

    /**
     * ¿Puede el solicitante asignar/gestionar el rol {@code targetRole} dentro de orgId?
     * S1-02 / SEC-13:
     *  - SUPERADMIN global: siempre.
     *  - Si el solicitante NO es miembro de orgId (roleInOrg == null) → false.
     *  - Nadie (salvo superadmin) puede asignar SUPERADMIN, y solo se asignan
     *    roles que la matriz UserRole.canManage permite.
     */
    public boolean canManage(Authentication auth, String orgId, String targetRole) {
        if (isSuperadmin(auth)) return true;
        String myRole = roleInOrg(auth, orgId);
        if (myRole == null) return false;
        return allows(myRole, targetRole);
    }

    /**
     * S1-02: cambio de rol. Valida el rol ACTUAL del objetivo en orgId
     * (debe ser de rango menor al mío) Y el rol destino (también menor al mío).
     * Si el objetivo no pertenece a orgId → false (el servicio además da 404).
     */
    public boolean canChangeRole(Authentication auth, String targetUserId, String orgId, String newRole) {
        if (isSuperadmin(auth)) return true;
        return canManageInOrg(auth, targetUserId, orgId) && canManage(auth, orgId, newRole);
    }

    /**
     * S1-01: ¿puede el solicitante editar/borrar al usuario {@code targetUserId}?
     * Exige que en ALGUNA org compartida el solicitante tenga un rango
     * estrictamente mayor que el rol del objetivo en esa misma org.
     */
    public boolean canManageUser(Authentication auth, String targetUserId) {
        if (auth == null || targetUserId == null) return false;
        UserProfile target = users.findById(targetUserId).orElse(null);
        if (target == null || target.getOrgAssignments() == null) return false;
        // S1-09: nadie (salvo SUPERADMIN, evaluado aparte) gestiona a un SUPERADMIN.
        if (hasSuperadminAssignment(target)) return false;
        for (UserProfile.OrgAssignment a : target.getOrgAssignments()) {
            if (a.getOrgId() == null || a.getRole() == null) continue;
            if (outranks(auth, a.getOrgId().toHexString(), a.getRole().name())) return true;
        }
        return false;
    }

    /**
     * S1-09 / S1-SEC-02: ¿puede gestionar al objetivo en TODAS sus orgs? Se exige
     * para cambiar datos globales (email). Falso si el objetivo es SUPERADMIN en
     * alguna org o no tiene asignaciones.
     */
    public boolean canManageUserEverywhere(Authentication auth, String targetUserId) {
        if (auth == null || targetUserId == null) return false;
        UserProfile target = users.findById(targetUserId).orElse(null);
        if (target == null || target.getOrgAssignments() == null || target.getOrgAssignments().isEmpty()) return false;
        if (hasSuperadminAssignment(target)) return false;
        for (UserProfile.OrgAssignment a : target.getOrgAssignments()) {
            if (a.getOrgId() == null || a.getRole() == null) return false;
            if (!outranks(auth, a.getOrgId().toHexString(), a.getRole().name())) return false;
        }
        return true;
    }

    /** S1-09: ¿puede gestionar una membresía concreta (orgId, rol actual)? */
    public boolean canManageAssignment(Authentication auth, String orgId, String targetRole) {
        return outranks(auth, orgId, targetRole);
    }

    private static boolean hasSuperadminAssignment(UserProfile p) {
        return p.getOrgAssignments().stream().anyMatch(a -> a.getRole() == UserRole.SUPERADMIN);
    }

    /**
     * S1-01: ¿puede el solicitante gestionar al usuario {@code targetUserId}
     * dentro de {@code orgId}? Usa el rol ACTUAL del objetivo en esa org.
     * Si el objetivo no pertenece a la org → false.
     */
    public boolean canManageInOrg(Authentication auth, String targetUserId, String orgId) {
        String targetRole = targetRoleInOrg(targetUserId, orgId);
        return targetRole != null && outranks(auth, orgId, targetRole);
    }

    /**
     * S1-03: ¿puede ver el perfil de targetUserId? Sí si es él mismo, o si tiene
     * rol de staff (ADMINISTRADOR/SUPERVISOR/OPERATIVO) en alguna org donde el
     * objetivo esté asignado. (SUPERADMIN se evalúa aparte en la SpEL.)
     */
    public boolean canViewUser(Authentication auth, String targetUserId) {
        if (auth == null || targetUserId == null) return false;
        if (targetUserId.equals(auth.getName())) return true;
        UserProfile target = users.findById(targetUserId).orElse(null);
        if (target == null || target.getOrgAssignments() == null) return false;
        for (UserProfile.OrgAssignment a : target.getOrgAssignments()) {
            if (a.getOrgId() != null
                    && hasRoleInOrg(auth, a.getOrgId().toHexString(), STAFF_ROLES)) {
                return true;
            }
        }
        return false;
    }

    /** Rol actual del usuario objetivo en orgId (null si no está asignado o no existe). */
    public String targetRoleInOrg(String targetUserId, String orgId) {
        if (targetUserId == null || orgId == null) return null;
        UserProfile target = users.findById(targetUserId).orElse(null);
        if (target == null || target.getOrgAssignments() == null) return null;
        for (UserProfile.OrgAssignment a : target.getOrgAssignments()) {
            if (a.getOrgId() != null && a.getRole() != null
                    && a.getOrgId().toHexString().equalsIgnoreCase(orgId)) {
                return a.getRole().name();
            }
        }
        return null;
    }

    /** true si el solicitante es miembro de orgId y la matriz de roles le permite gestionar targetRole. */
    private boolean outranks(Authentication auth, String orgId, String targetRole) {
        return allows(roleInOrg(auth, orgId), targetRole);
    }

    /**
     * Matriz de gestión null-safe (S1-02). Usa {@link UserRole#canManage}:
     * ADMINISTRADOR → SUPERVISOR/OPERATIVO/CONDOMINO; SUPERVISOR → CONDOMINO;
     * OPERATIVO/CONDOMINO → nadie. SUPERADMIN nunca es objetivo gestionable
     * por un no-superadmin. Roles desconocidos o null → false (sin NPE de Map.of).
     */
    private static boolean allows(String actorRole, String targetRole) {
        UserRole actor = parseRole(actorRole);
        UserRole target = parseRole(targetRole);
        if (actor == null || target == null) return false;
        if (target == UserRole.SUPERADMIN && actor != UserRole.SUPERADMIN) return false;
        return UserRole.canManage(actor, target);
    }

    private static UserRole parseRole(String role) {
        if (role == null) return null;
        try {
            return UserRole.valueOf(role.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Devuelve el rol del usuario en un orgId específico, o {@code null} si no
     * es miembro (S1-02 / SEC-13: antes devolvía "OPERATIVO" a no-miembros).
     */
    public String roleInOrg(Authentication auth, String orgId) {
        if (auth == null || orgId == null) return null;
        for (Map<String, String> m : orgs(auth)) {
            if (orgId.equalsIgnoreCase(m.get("orgId"))) return m.get("role");
        }
        return null;
    }

    /**
     * Extrae el userId (sub) del principal.
     */
    public String userId(Authentication auth) {
        return auth == null ? null : String.valueOf(auth.getPrincipal());
    }

    /**
     * Obtiene todos los orgs del token como lista de maps {orgId,role}.
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, String>> orgs(Authentication auth) {
        if (auth == null) return List.of();
        Object details = auth.getDetails();
        if (!(details instanceof Map<?, ?> det)) return List.of();

        Object raw = det.get("orgs");
        if (!(raw instanceof List<?> list)) return List.of();

        List<Map<String, String>> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                String orgId = valStr(m.get("orgId"));
                String role = valStr(m.get("role"));
                if (orgId != null && role != null) {
                    out.add(Map.of("orgId", orgId, "role", role));
                }
            }
        }
        return out;
    }

    private static String valStr(Object o) {
        return (o == null) ? null : String.valueOf(o);
    }
}