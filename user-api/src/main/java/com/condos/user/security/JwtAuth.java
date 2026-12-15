package com.condos.user.security;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.*;

@Component("jwtAuth")
public class JwtAuth {

    private static final Map<String, Integer> RANK = Map.of(
            "SUPERADMIN", 4,
            "ADMINISTRADOR", 3,
            "SUPERVISOR", 2,
            "OPERATIVO", 1,
            "CONDOMINO", 0
    );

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
     * Verifica si el usuario autenticado puede gestionar (editar/borrar) a otro
     * usuario con cierto rol dentro de un orgId.
     */
    public boolean canManage(Authentication auth, String orgId, String targetRole) {
        String myRole = roleInOrg(auth, orgId);
        if ("SUPERADMIN".equals(myRole)) return true; // siempre puede
        return RANK.getOrDefault(myRole, 0) > RANK.getOrDefault(targetRole, 0);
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
        for (UserProfile.OrgAssignment a : target.getOrgAssignments()) {
            if (a.getOrgId() == null || a.getRole() == null) continue;
            if (outranks(auth, a.getOrgId().toHexString(), a.getRole().name())) return true;
        }
        return false;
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

    /** true si el solicitante es miembro de orgId con rango estrictamente mayor a targetRole. */
    private boolean outranks(Authentication auth, String orgId, String targetRole) {
        Integer mine = rank(memberRole(auth, orgId));
        Integer theirs = rank(targetRole);
        return mine != null && theirs != null && mine > theirs;
    }

    /** Rol del solicitante en orgId o null si no es miembro (no usa el default de roleInOrg). */
    private String memberRole(Authentication auth, String orgId) {
        if (auth == null || orgId == null) return null;
        for (Map<String, String> m : orgs(auth)) {
            if (orgId.equalsIgnoreCase(m.get("orgId"))) return m.get("role");
        }
        return null;
    }

    /** Rango null-safe (Map.of no admite claves null). */
    private static Integer rank(String role) {
        return role == null ? null : RANK.get(role);
    }

    /**
     * Devuelve el rol del usuario en un orgId específico.
     */
    public String roleInOrg(Authentication auth, String orgId) {
        if (auth == null || orgId == null) return "OPERATIVO";
        for (Map<String, String> m : orgs(auth)) {
            if (orgId.equals(m.get("orgId"))) return m.get("role");
        }
        return "OPERATIVO";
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