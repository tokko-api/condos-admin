package com.condos.billing.security;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Authentication como lo deja billing JwtAuthFilter: details { orgs, roles, token }. */
public final class TestAuth {
    public static final String TOKEN = "test-token";

    private TestAuth() {}

    public static Authentication auth(String userId, String... orgRolePairs) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        List<String> roles = new ArrayList<>();
        for (int i = 0; i < orgRolePairs.length; i += 2) {
            orgs.add(Map.of("orgId", orgRolePairs[i], "role", orgRolePairs[i + 1]));
            roles.add(orgRolePairs[i + 1]);
        }
        var a = new UsernamePasswordAuthenticationToken(userId, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        Map<String, Object> details = new HashMap<>();
        details.put("orgs", orgs);
        details.put("roles", roles);
        details.put("token", TOKEN);
        a.setDetails(details);
        return a;
    }
}
