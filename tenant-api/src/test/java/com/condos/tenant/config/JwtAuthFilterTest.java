package com.condos.tenant.config;

import com.condos.shared.security.JwtService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** S1-01 / S1-13: el filtro de tenant-api lee el formato multi-org {orgs:[{orgId,role}]}. */
class JwtAuthFilterTest {

    private JwtService jwt;
    private JwtAuthFilter filter;

    @BeforeEach
    void setUp() {
        jwt = new JwtService();
        ReflectionTestUtils.setField(jwt, "secret", "test-secret-test-secret-test-secret-123456");
        ReflectionTestUtils.setField(jwt, "issuer", "condos-test");
        ReflectionTestUtils.setField(jwt, "expMin", 5L);
        filter = new JwtAuthFilter(jwt);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void run(String token) throws Exception {
        var req = new MockHttpServletRequest();
        if (token != null) req.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiOrgTokenPopulatesDetailsAndAuthorities() throws Exception {
        String token = jwt.generate("u1", "u@x.mx", List.of(
                new JwtService.OrgRole("A", "ADMINISTRADOR"),
                new JwtService.OrgRole("B", "CONDOMINO")), 1L);

        run(token);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth.getName()).isEqualTo("u1");
        assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .contains("ROLE_USER", "ADMINISTRADOR@A", "CONDOMINO@B")
                .doesNotContain("SUPERADMIN", "ROLE_SUPERADMIN");
        var details = (Map<String, Object>) auth.getDetails();
        assertThat((List<Map<String, Object>>) details.get("orgs"))
                .containsExactlyInAnyOrder(Map.of("orgId", "A", "role", "ADMINISTRADOR"),
                        Map.of("orgId", "B", "role", "CONDOMINO"));
    }

    @Test
    void superadminTokenGetsSuperadminAuthorities() throws Exception {
        run(jwt.generate("root", "r@x.mx", List.of(new JwtService.OrgRole("000000000000000000000000", "SUPERADMIN")), 1L));

        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .contains("SUPERADMIN", "ROLE_SUPERADMIN");
    }

    @Test
    void invalidTokenLeavesContextEmpty() throws Exception {
        run("not-a-jwt");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
