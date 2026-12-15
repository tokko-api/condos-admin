package com.condos.tenant.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class JwtAuthTest {

    private final JwtAuth jwtAuth = new JwtAuth();

    static Authentication auth(String userId, String... orgRolePairs) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        for (int i = 0; i < orgRolePairs.length; i += 2) {
            orgs.add(Map.of("orgId", orgRolePairs[i], "role", orgRolePairs[i + 1]));
        }
        var a = new UsernamePasswordAuthenticationToken(userId, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        a.setDetails(Map.of("orgs", orgs));
        return a;
    }

    @Test
    void condominoIsMemberOfItsOrgOnly() {
        var a = auth("u1", "A", "CONDOMINO");
        assertThat(jwtAuth.isMemberOf(a, "A")).isTrue();
        assertThat(jwtAuth.isMemberOf(a, "B")).isFalse();
        assertThat(jwtAuth.isSuperadmin(a)).isFalse();
    }

    @Test
    void hasRoleInOrgChecksBothOrgAndRole() {
        var a = auth("u1", "A", "ADMINISTRADOR", "B", "CONDOMINO");
        assertThat(jwtAuth.hasRoleInOrg(a, "A", List.of("ADMINISTRADOR"))).isTrue();
        assertThat(jwtAuth.hasRoleInOrg(a, "B", List.of("ADMINISTRADOR"))).isFalse();
        assertThat(jwtAuth.orgIds(a)).containsExactlyInAnyOrder("A", "B");
    }

    @Test
    void superadminDetectedFromOrgs() {
        var a = auth("root", "000000000000000000000000", "SUPERADMIN");
        assertThat(jwtAuth.isSuperadmin(a)).isTrue();
    }

    @Test
    void nullOrLegacyDetailsAreNotMembers() {
        assertThat(jwtAuth.isMemberOf(null, "A")).isFalse();
        var legacy = new UsernamePasswordAuthenticationToken("u", null, List.of());
        legacy.setDetails("A"); // formato legado: details = orgId
        assertThat(jwtAuth.isMemberOf(legacy, "A")).isFalse();
    }
}
