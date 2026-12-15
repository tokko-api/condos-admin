package com.condos.tenant.web;

import com.condos.tenant.model.Tenant;
import com.condos.tenant.security.JwtAuth;
import com.condos.tenant.service.TenantService;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S1-01 / S1-13: @PreAuthorize/@PostAuthorize reales de TenantController. */
@SpringJUnitConfig(TenantControllerSecurityTest.Cfg.class)
class TenantControllerSecurityTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final String ROOT = "000000000000000000000000";

    @Configuration
    @EnableMethodSecurity
    @Import(TenantController.class)
    static class Cfg {
        @Bean TenantService tenantService() { return mock(TenantService.class); }
        @Bean JwtAuth jwtAuth() { return new JwtAuth(); }
    }

    @Autowired TenantController controller;
    @Autowired TenantService service;

    /** Mismas authorities que deja JwtAuthFilter: ROLE_USER, rol@org y SUPERADMIN/ROLE_SUPERADMIN. */
    static Authentication login(String orgId, String role) {
        List<GrantedAuthority> auths = new ArrayList<>();
        auths.add(new SimpleGrantedAuthority("ROLE_USER"));
        if ("SUPERADMIN".equals(role)) {
            auths.add(new SimpleGrantedAuthority("SUPERADMIN"));
            auths.add(new SimpleGrantedAuthority("ROLE_SUPERADMIN"));
        } else {
            auths.add(new SimpleGrantedAuthority(role + "@" + orgId));
        }
        var a = new UsernamePasswordAuthenticationToken("u", null, auths);
        a.setDetails(Map.of("orgs", List.of(Map.of("orgId", orgId, "role", role))));
        SecurityContextHolder.getContext().setAuthentication(a);
        return a;
    }

    static Tenant tenant(String id) {
        var t = new Tenant();
        t.id = new ObjectId(id);
        t.slug = "slug-" + id.charAt(0);
        return t;
    }

    @BeforeEach
    void setUp() {
        reset(service);
        when(service.getBySlugActive("slug-a")).thenReturn(tenant(A));
        when(service.getById(A)).thenReturn(tenant(A));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void condominoCannotCreateTenant() {
        login(A, "CONDOMINO");
        assertThatThrownBy(() -> controller.create(null)).isInstanceOf(AccessDeniedException.class);
        verify(service, never()).create(any());
    }

    @Test
    void adminCannotCreateTenantButSuperadminCan() {
        login(A, "ADMINISTRADOR");
        assertThatThrownBy(() -> controller.create(null)).isInstanceOf(AccessDeniedException.class);
        login(ROOT, "SUPERADMIN");
        try { controller.create(null); } catch (NullPointerException ignored) { /* mock devuelve null */ }
        verify(service).create(any());
    }

    @Test
    void getBySlugMemberAllowedNonMemberDenied() {
        login(A, "CONDOMINO");
        assertThat(controller.getBySlug("slug-a").id()).isEqualTo(A);
        login(B, "ADMINISTRADOR");
        assertThatThrownBy(() -> controller.getBySlug("slug-a")).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void getByIdAnyRoleOfThatOrgAllowed() {
        login(A, "CONDOMINO");
        assertThat(controller.getById(A).id()).isEqualTo(A);
        login(B, "ADMINISTRADOR");
        assertThatThrownBy(() -> controller.getById(A)).isInstanceOf(AccessDeniedException.class);
    }
}
