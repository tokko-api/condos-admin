package com.condos.user.security;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Construye un Authentication como lo deja el filtro JWT de user-api (details.orgs). */
public final class TestAuth {
    private TestAuth() {}

    /** auth("u1", "orgA", "ADMINISTRADOR", "orgB", "CONDOMINO") */
    public static Authentication auth(String userId, String... orgRolePairs) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        List<GrantedAuthority> auths = new ArrayList<>();
        auths.add(new SimpleGrantedAuthority("ROLE_USER"));
        for (int i = 0; i < orgRolePairs.length; i += 2) {
            orgs.add(Map.of("orgId", orgRolePairs[i], "role", orgRolePairs[i + 1]));
            if ("SUPERADMIN".equals(orgRolePairs[i + 1])) {
                auths.add(new SimpleGrantedAuthority("ROLE_SUPERADMIN"));
            }
        }
        var a = new UsernamePasswordAuthenticationToken(userId, null, auths);
        Map<String, Object> details = new HashMap<>();
        details.put("orgs", orgs);
        a.setDetails(details);
        return a;
    }
}
