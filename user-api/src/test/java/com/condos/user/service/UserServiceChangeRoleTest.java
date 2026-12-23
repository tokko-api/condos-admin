package com.condos.user.service;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.dto.CreateUserRequest;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S1-02: UserService.changeRole / create no escalan privilegios. */
class UserServiceChangeRoleTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private UserProfileRepository repo;
    private AuthApiClient authApi;
    private UserService service;

    @BeforeEach
    void setUp() {
        repo = mock(UserProfileRepository.class);
        authApi = mock(AuthApiClient.class);
        service = new UserService(repo, authApi, new JwtAuth(repo), mock(MongoTemplate.class));
    }

    private static UserProfile userIn(String orgId, UserRole role) {
        List<UserProfile.OrgAssignment> as = new ArrayList<>();
        as.add(UserProfile.OrgAssignment.builder().orgId(new ObjectId(orgId)).role(role).status(UserStatus.ACTIVE).build());
        return UserProfile.builder().id("t").email("t@x.mx").orgAssignments(as).build();
    }

    private static HttpStatus statusOf(Throwable t) {
        return HttpStatus.valueOf(((ResponseStatusException) t).getStatusCode().value());
    }

    @Test
    void changeRoleForOrgWithoutAssignmentIs404AndDoesNotSave() {
        when(repo.findById("t")).thenReturn(Optional.of(userIn(A, UserRole.CONDOMINO)));

        assertThatThrownBy(() -> service.changeRole("t", B, "CONDOMINO"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.NOT_FOUND));
        verify(repo, never()).save(any());
    }

    @Test
    void changeRoleToSuperadminIs400AndDoesNotSave() {
        when(repo.findById("t")).thenReturn(Optional.of(userIn(A, UserRole.ADMINISTRADOR)));

        assertThatThrownBy(() -> service.changeRole("t", A, "superadmin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(repo, never()).save(any());
    }

    @Test
    void changeRoleHappyPathUpdatesExistingAssignment() {
        var u = userIn(A, UserRole.OPERATIVO);
        when(repo.findById("t")).thenReturn(Optional.of(u));

        var res = service.changeRole("t", A, "SUPERVISOR");

        assertThat(res.orgs()).singleElement().satisfies(o -> assertThat(o.role()).isEqualTo("SUPERVISOR"));
        assertThat(u.getOrgAssignments()).hasSize(1);
        verify(repo).save(u);
        verify(authApi).revokeSessions("t"); // S11-02 (ARQ-36)
    }

    /** S11-02 (ARQ-36): si auth-api no revoca, 503 y el rol NO cambia; el mismo rol no cierra sesiones. */
    @Test
    void changeRoleFailsClosedWhenRevocationFailsAndSameRoleIsNoOp() {
        var u = userIn(A, UserRole.OPERATIVO);
        when(repo.findById("t")).thenReturn(Optional.of(u));
        doThrow(new RuntimeException("auth-api caído")).when(authApi).revokeSessions("t");

        assertThatThrownBy(() -> service.changeRole("t", A, "SUPERVISOR"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(u.getOrgAssignments().get(0).role).isEqualTo(UserRole.OPERATIVO);
        verify(repo, never()).save(any());

        service.changeRole("t", A, "operativo");
        verify(authApi, times(1)).revokeSessions("t"); // solo el intento anterior
    }

    @Test
    void createWithSuperadminRoleIs400() {
        var req = new CreateUserRequest("x@x.mx", "X", A, UserRole.SUPERADMIN, true, null);
        assertThatThrownBy(() -> service.create(null, req))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(authApi);
        verify(repo, never()).save(any());
    }

    /** QA-S3-H6 (D9): la pre-validación de user-api rechaza la contraseña débil ANTES de provisionar en auth-api. */
    @Test
    void createWithWeakTempPasswordIs400BeforeProvisioning() {
        var req = new CreateUserRequest("nueva@x.mx", "Nueva", A, UserRole.CONDOMINO, true, "gatoverde"); // 9
        assertThatThrownBy(() -> service.create(null, req))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(authApi, never()).provisionAccount(any(), any());
        verify(repo, never()).save(any());
    }
}
