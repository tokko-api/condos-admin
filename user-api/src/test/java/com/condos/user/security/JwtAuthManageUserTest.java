package com.condos.user.security;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.condos.user.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S1-01: canManageUser / canManageInOrg (reemplazan #orgId/#targetRole inexistentes). */
public class JwtAuthManageUserTest {

    public static final String ORG_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    public static final String ORG_B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private UserProfileRepository repo;
    private JwtAuth jwtAuth;

    @BeforeEach
    void setUp() {
        repo = mock(UserProfileRepository.class);
        jwtAuth = new JwtAuth(repo);
    }

    public static UserProfile user(String id, String orgId, UserRole role) {
        List<UserProfile.OrgAssignment> as = new ArrayList<>();
        as.add(UserProfile.OrgAssignment.builder()
                .orgId(new ObjectId(orgId)).role(role).status(UserStatus.ACTIVE).build());
        return UserProfile.builder().id(id).email(id + "@x.mx").orgAssignments(as).build();
    }

    @Test
    void adminCanManageSupervisorOfSameOrg() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_A, UserRole.SUPERVISOR)));
        assertThat(jwtAuth.canManageUser(auth("me", ORG_A, "ADMINISTRADOR"), "t")).isTrue();
        assertThat(jwtAuth.canManageInOrg(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_A)).isTrue();
    }

    @Test
    void adminCannotManageOtherAdmin() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_A, UserRole.ADMINISTRADOR)));
        assertThat(jwtAuth.canManageUser(auth("me", ORG_A, "ADMINISTRADOR"), "t")).isFalse();
    }

    @Test
    void adminOfACannotManageUserOfB() {
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_B, UserRole.CONDOMINO)));
        assertThat(jwtAuth.canManageUser(auth("me", ORG_A, "ADMINISTRADOR"), "t")).isFalse();
        assertThat(jwtAuth.canManageInOrg(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_B)).isFalse();
    }

    @Test
    void unknownTargetOrNotAssignedIsFalse() {
        when(repo.findById("nobody")).thenReturn(Optional.empty());
        when(repo.findById("t")).thenReturn(Optional.of(user("t", ORG_B, UserRole.CONDOMINO)));
        assertThat(jwtAuth.canManageUser(auth("me", ORG_A, "ADMINISTRADOR"), "nobody")).isFalse();
        // el objetivo no pertenece a A → no se puede gestionar "en A"
        assertThat(jwtAuth.canManageInOrg(auth("me", ORG_A, "ADMINISTRADOR"), "t", ORG_A)).isFalse();
    }
}
