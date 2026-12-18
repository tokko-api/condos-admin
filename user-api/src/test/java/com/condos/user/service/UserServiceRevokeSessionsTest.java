package com.condos.user.service;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S4-02 (SEC-12): suspender o archivar revoca las sesiones en auth-api ANTES de guardar el cambio. */
class UserServiceRevokeSessionsTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";

    private UserProfileRepository repo;
    private AuthApiClient authApi;
    private UserService service;

    @BeforeEach
    void setUp() {
        repo = mock(UserProfileRepository.class);
        authApi = mock(AuthApiClient.class);
        service = new UserService(repo, authApi, new JwtAuth(repo), mock(MongoTemplate.class));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private UserProfile user(UserStatus status) {
        List<UserProfile.OrgAssignment> as = new ArrayList<>();
        as.add(UserProfile.OrgAssignment.builder().orgId(new ObjectId(A)).role(UserRole.CONDOMINO).status(status).build());
        var u = UserProfile.builder().id("acc-1").email("t@x.mx").orgAssignments(as).build();
        when(repo.findById("acc-1")).thenReturn(Optional.of(u));
        return u;
    }

    @Test
    void suspendAndArchiveRevokeSessionsBeforeSaving() {
        var u = user(UserStatus.ACTIVE);
        service.changeStatus("acc-1", A, UserStatus.SUSPENDED);
        var order = inOrder(authApi, repo);
        order.verify(authApi).revokeSessions("acc-1");
        order.verify(repo).save(u);

        service.changeStatus("acc-1", A, UserStatus.ARCHIVED);
        verify(authApi, times(2)).revokeSessions("acc-1");
    }

    @Test
    void reactivatingOrNoOpDoesNotRevoke() {
        user(UserStatus.SUSPENDED);
        service.changeStatus("acc-1", A, UserStatus.ACTIVE);
        service.changeStatus("acc-1", A, UserStatus.ACTIVE); // ya activo: no-op
        verify(authApi, never()).revokeSessions(any());
    }

    @Test
    void authApiFailureIs503AndNothingIsSaved() {
        var u = user(UserStatus.ACTIVE);
        doThrow(new IllegalStateException("auth-api caído")).when(authApi).revokeSessions("acc-1");
        assertThatThrownBy(() -> service.changeStatus("acc-1", A, UserStatus.SUSPENDED))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value()));
        verify(repo, never()).save(any());
        assertThat(u.getOrgAssignments().get(0).getStatus()).isEqualTo(UserStatus.ACTIVE);
    }

    @Test
    void softDeleteRevokesSessions() {
        var u = user(UserStatus.ACTIVE);
        var superadmin = new UsernamePasswordAuthenticationToken("root", null,
                List.of(new SimpleGrantedAuthority("ROLE_SUPERADMIN")));
        SecurityContextHolder.getContext().setAuthentication(superadmin);
        service.delete(superadmin, "acc-1");
        var order = inOrder(authApi, repo);
        order.verify(authApi).revokeSessions("acc-1");
        order.verify(repo).save(u);
    }
}
