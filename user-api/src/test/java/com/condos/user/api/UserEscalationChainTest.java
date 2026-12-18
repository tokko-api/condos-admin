package com.condos.user.api;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.dto.CreateUserRequest;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import com.condos.user.service.AuthApiClient;
import com.condos.user.service.UserService;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.condos.user.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * S1-09: cadena de escalamiento S1-SEC-01 + S1-SEC-02 + S1-SEC-03 de la revisión
 * de Seguridad, con UserController + UserService REALES, method security activa
 * y un "Mongo" en memoria (repo mock respaldado por un Map).
 * Con el código anterior: el paso 1 agregaba al superadmin a la org A, el paso 4
 * le cambiaba el email y el DELETE lo archivaba en todas sus orgs.
 */
@SpringJUnitConfig(UserEscalationChainTest.Cfg.class)
class UserEscalationChainTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final String ROOT = "000000000000000000000000";
    static final String SA_ID = "e0de4c67-c035-4d02-860d-b949da947eb1";
    static final String SA_EMAIL = "superadmin@system.local";

    @Configuration
    @EnableMethodSecurity
    @Import({UserController.class, UserService.class, com.condos.user.service.SupervisorUserScope.class})
    static class Cfg {
        @Bean UserProfileRepository userProfileRepository() { return mock(UserProfileRepository.class); }
        @Bean AuthApiClient authApiClient() { return mock(AuthApiClient.class); }
        @Bean com.condos.user.service.BoardScopeClient boardScopeClient() { return mock(com.condos.user.service.BoardScopeClient.class); }
        @Bean MongoTemplate mongoTemplate() { return mock(MongoTemplate.class); }
        @Bean JwtAuth jwtAuth(UserProfileRepository repo) { return new JwtAuth(repo); }
    }

    @Autowired UserController controller;
    @Autowired UserProfileRepository repo;
    @Autowired AuthApiClient authApi;

    private final Map<String, UserProfile> db = new HashMap<>();
    private final Authentication adminA = auth("adminA", A, "ADMINISTRADOR");

    @BeforeEach
    void setUp() {
        reset(repo, authApi);
        db.clear();
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(db.get((String) inv.getArgument(0))));
        when(repo.findByEmail(anyString())).thenAnswer(inv -> db.values().stream()
                .filter(p -> inv.getArgument(0).equals(p.email)).findFirst());
        when(repo.save(any(UserProfile.class))).thenAnswer(inv -> {
            UserProfile p = inv.getArgument(0);
            db.put(p.id, p);
            return p;
        });
        put(profile(SA_ID, SA_EMAIL, ROOT, UserRole.SUPERADMIN));
        put(profile("adminB", "admin@b.mx", B, UserRole.ADMINISTRADOR));
        SecurityContextHolder.getContext().setAuthentication(adminA);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void put(UserProfile p) { db.put(p.id, p); }

    private static UserProfile profile(String id, String email, String org, UserRole role) {
        List<UserProfile.OrgAssignment> as = new ArrayList<>();
        as.add(UserProfile.OrgAssignment.builder().orgId(new ObjectId(org)).role(role).status(UserStatus.ACTIVE).build());
        return UserProfile.builder().id(id).email(email).orgAssignments(as).build();
    }

    private static int status(Throwable t) {
        return ((ResponseStatusException) t).getStatusCode().value();
    }

    @Test
    void step1_adminCannotPullExistingUserIntoOrg_SEC01() {
        when(authApi.findAccountIdByEmail(SA_EMAIL)).thenReturn(Optional.of(SA_ID));

        assertThatThrownBy(() -> controller.create(adminA,
                new CreateUserRequest(SA_EMAIL, "x", A, UserRole.CONDOMINO, false, null)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.CONFLICT.value()));

        assertThat(db.get(SA_ID).orgAssignments).hasSize(1);
        verify(repo, never()).save(any());
        verify(authApi, never()).provisionAccount(anyString(), anyString());
    }

    @Test
    void createCannotOverwriteRoleOfExistingMember_SEC01b() {
        put(profile("otherAdmin", "other@a.mx", A, UserRole.ADMINISTRADOR));
        when(authApi.findAccountIdByEmail("other@a.mx")).thenReturn(Optional.of("otherAdmin"));

        assertThatThrownBy(() -> controller.create(adminA,
                new CreateUserRequest("other@a.mx", "x", A, UserRole.CONDOMINO, false, null)))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(db.get("otherAdmin").orgAssignments.get(0).role).isEqualTo(UserRole.ADMINISTRADOR);
    }

    @Test
    void fullChainCannotReachSuperadmin_SEC02() {
        // Aunque el superadmin YA fuera CONDOMINO en A (datos previos o paso 1 de antes)...
        db.get(SA_ID).orgAssignments.add(UserProfile.OrgAssignment.builder()
                .orgId(new ObjectId(A)).role(UserRole.CONDOMINO).status(UserStatus.ACTIVE).build());
        // paso 2: cuenta del atacante, CONDOMINO en A
        put(profile("x", "x@evil.mx", A, UserRole.CONDOMINO));

        // paso 3: liberar el email de X → el admin gestiona a X en todas sus orgs: permitido
        controller.update("x", new Dtos.UpdateUserRequest(null, "y@evil.mx"), adminA);
        assertThat(db.get("x").email).isEqualTo("y@evil.mx");

        // paso 4: poner x@evil.mx al superadmin → DENEGADO (es SUPERADMIN en otra org)
        assertThatThrownBy(() -> controller.update(SA_ID, new Dtos.UpdateUserRequest(null, "x@evil.mx"), adminA))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(db.get(SA_ID).email).isEqualTo(SA_EMAIL);
    }

    @Test
    void adminCannotChangeEmailOfUserWhoBelongsToOtherOrg() {
        var shared = profile("shared", "s@x.mx", A, UserRole.CONDOMINO);
        shared.orgAssignments.add(UserProfile.OrgAssignment.builder()
                .orgId(new ObjectId(B)).role(UserRole.ADMINISTRADOR).status(UserStatus.ACTIVE).build());
        put(shared);

        assertThatThrownBy(() -> controller.update("shared", new Dtos.UpdateUserRequest(null, "new@x.mx"), adminA))
                .isInstanceOf(AccessDeniedException.class);
        // fullName sí (lo puede gestionar en A)
        controller.update("shared", new Dtos.UpdateUserRequest("Nombre", null), adminA);
        assertThat(db.get("shared").fullName).isEqualTo("Nombre");
    }

    @Test
    void emailAlreadyUsedIs409() {
        put(profile("x", "x@evil.mx", A, UserRole.CONDOMINO));
        assertThatThrownBy(() -> controller.update("x", new Dtos.UpdateUserRequest(null, "admin@b.mx"), adminA))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.CONFLICT.value()));
    }

    @Test
    void deleteOnlyArchivesMembershipsTheRequesterManages_SEC03() {
        var shared = profile("shared", "s@x.mx", A, UserRole.CONDOMINO);
        shared.orgAssignments.add(UserProfile.OrgAssignment.builder()
                .orgId(new ObjectId(B)).role(UserRole.ADMINISTRADOR).status(UserStatus.ACTIVE).build());
        put(shared);

        controller.delete("shared", adminA);

        assertThat(db.get("shared").orgAssignments)
                .extracting(a -> a.orgId.toHexString() + ":" + a.status)
                .containsExactly(A + ":ARCHIVED", B + ":ACTIVE");
    }

    @Test
    void adminCannotDeleteSuperadmin() {
        db.get(SA_ID).orgAssignments.add(UserProfile.OrgAssignment.builder()
                .orgId(new ObjectId(A)).role(UserRole.CONDOMINO).status(UserStatus.ACTIVE).build());

        assertThatThrownBy(() -> controller.delete(SA_ID, adminA)).isInstanceOf(AccessDeniedException.class);
        assertThat(db.get(SA_ID).orgAssignments).allMatch(a -> a.status == UserStatus.ACTIVE);
    }

    @Test
    void superadminDeleteArchivesEverything() {
        var root = auth("root", ROOT, "SUPERADMIN");
        SecurityContextHolder.getContext().setAuthentication(root);
        controller.delete("adminB", root);
        assertThat(db.get("adminB").orgAssignments).allMatch(a -> a.status == UserStatus.ARCHIVED);
    }
}
