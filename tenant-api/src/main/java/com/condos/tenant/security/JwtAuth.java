package com.condos.tenant.security;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Helper de autorización usado en las expresiones @PreAuthorize/@PostAuthorize
 * de tenant-api (bean "jwtAuth"). Lee auth.getDetails().orgs, que llena
 * {@link com.condos.tenant.config.JwtAuthFilter}.
 */
@Component("jwtAuth")
public class JwtAuth {

    /** ¿Tiene rol SUPERADMIN global? */
    public boolean isSuperadmin(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return false;
        if (auth.getAuthorities() != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_SUPERADMIN".equals(a.getAuthority()))) {
            return true;
        }
        for (Map<String, String> m : orgs(auth)) {
            if ("SUPERADMIN".equals(m.get("role"))) return true;
        }
        return false;
    }

    /** ¿Tiene alguno de los roles requeridos dentro de ese orgId? */
    public boolean hasRoleInOrg(Authentication auth, String orgId, Collection<String> rolesReq) {
        if (auth == null || !auth.isAuthenticated() || orgId == null || rolesReq == null) return false;
        for (Map<String, String> m : orgs(auth)) {
            if (orgId.equals(m.get("orgId")) && rolesReq.contains(m.get("role"))) return true;
        }
        return false;
    }

    /** ¿Es miembro (cualquier rol, incluido CONDOMINO) de esa org? */
    public boolean isMemberOf(Authentication auth, String orgId) {
        return orgId != null && orgIds(auth).contains(orgId);
    }

    /** orgIds presentes en el token (sin importar el rol). */
    public Set<String> orgIds(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return Set.of();
        Set<String> out = new HashSet<>();
        for (Map<String, String> m : orgs(auth)) {
            out.add(m.get("orgId"));
        }
        return out;
    }

    /** Lista de {orgId, role} del token (auth.getDetails().orgs). */
    public List<Map<String, String>> orgs(Authentication auth) {
        if (auth == null) return List.of();
        Object details = auth.getDetails();
        if (!(details instanceof Map<?, ?> det)) return List.of();
        Object raw = det.get("orgs");
        if (!(raw instanceof Collection<?> col)) return List.of();

        List<Map<String, String>> out = new ArrayList<>();
        for (Object o : col) {
            if (o instanceof Map<?, ?> m && m.get("orgId") != null && m.get("role") != null) {
                out.add(Map.of("orgId", String.valueOf(m.get("orgId")), "role", String.valueOf(m.get("role"))));
            }
        }
        return out;
    }
}
