package com.condos.user.security;

import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static com.condos.user.security.JwtAuthManageUserTest.ORG_A;
import static com.condos.user.security.JwtAuthManageUserTest.ORG_B;
import static com.condos.user.security.JwtAuthManageUserTest.user;
import static com.condos.user.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S1-02 criterios de seguridad: rol actual del objetivo + rol destino. */
class JwtAuthChangeRoleTest {

    private UserProfileRepository repo;
    private JwtAuth jwtAuth;

    @BeforeEach
    void setUp() {
        repo = mock(UserProfileRepository.class);
        jwtAuth = new JwtAuth(repo);
    }

    @Test
    void adminCanPromoteOperativoToSupervisor() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_A, UserRole.OPERATIVO)));
        assertThat(jwtAuth.canChangeRole(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_A, "SUPERVISOR")).isTrue();
    }

    @Test
    void adminCannotPromoteToAdministrador() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_A, UserRole.SUPERVISOR)));
        assertThat(jwtAuth.canChangeRole(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_A, "ADMINISTRADOR")).isFalse();
    }

    @Test
    void adminCannotDemoteOtherAdmin() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_A, UserRole.ADMINISTRADOR)));
        assertThat(jwtAuth.canChangeRole(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_A, "CONDOMINO")).isFalse();
    }

    @Test
    void adminCannotChangeOwnRole() {
        when(repo.findById("me")).thenReturn(Optional.of(user("me", ORG_A, UserRole.ADMINISTRADOR)));
        assertThat(jwtAuth.canChangeRole(auth("me", ORG_A, "ADMINISTRADOR"), "me", ORG_A, "ADMINISTRADOR")).isFalse();
    }

    @Test
    void adminOfACannotTouchOrgB_SEC13() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_B, UserRole.CONDOMINO)));
        assertThat(jwtAuth.canChangeRole(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_B, "CONDOMINO")).isFalse();
    }

    @Test
    void escalationToSuperadminIsDenied_SEC02() {
        when(repo.findById("me")).thenReturn(Optional.of(user("me", ORG_A, UserRole.ADMINISTRADOR)));
        assertThat(jwtAuth.canChangeRole(auth("me", ORG_A, "ADMINISTRADOR"), "me",
                "000000000000000000000000", "SUPERADMIN")).isFalse();
    }
}
