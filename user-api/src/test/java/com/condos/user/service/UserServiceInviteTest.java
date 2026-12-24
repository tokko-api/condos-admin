package com.condos.user.service;

import com.condos.user.api.Dtos.AccessInfo;
import com.condos.user.api.Dtos.InviteOutcome;
import com.condos.user.api.Dtos.InviteRequest;
import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.dto.CreateUserRequest;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.security.JwtAuth;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S12-03: alta sin contraseña temporal + invitación por correo; reenviar; estado de acceso en el listado. */
class UserServiceInviteTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    UserProfileRepository repo = mock(UserProfileRepository.class);
    AuthApiClient authApi = mock(AuthApiClient.class);
    UserService service;
    Date exp = new Date(1_800_000_000_000L);

    @BeforeEach
    void setUp() {
        service = new UserService(repo, authApi, new JwtAuth(repo), mock(MongoTemplate.class));
        when(repo.findByEmail(anyString())).thenReturn(Optional.empty());
        when(repo.findById(anyString())).thenReturn(Optional.empty());
        when(authApi.provisionAccount(anyString(), any())).thenReturn("new-id");
        when(authApi.accessStates(any())).thenReturn(Map.of());
    }

    @Test
    void createWithoutPasswordProvisionsInvitedAccountAndSendsInvite() {
        when(authApi.invite(eq("new-id"), any())).thenReturn(new InviteOutcome(true, new Date(), exp));
        var req = new CreateUserRequest("op@x.mx", "Luis Op", A, UserRole.OPERATIVO, true, null, true, "Admin MX");
        var out = service.create(null, req);
        verify(authApi).provisionAccount("op@x.mx", null);
        var cap = ArgumentCaptor.forClass(AuthApiClient.InviteContext.class);
        verify(authApi).invite(eq("new-id"), cap.capture());
        assertThat(cap.getValue().kind()).isEqualTo("STAFF");
        // S12-06 (S12-REV-09): el nombre que manda el cliente se ignora (texto genérico en el correo)
        assertThat(cap.getValue().orgName()).isNull();
        assertThat(cap.getValue().role()).isEqualTo("OPERATIVO");
        assertThat(out.invite().sent()).isTrue();
        assertThat(out.accessState()).isEqualTo("INVITED");
        assertThat(out.inviteExpiresAt()).isEqualTo(exp);
    }

    @Test
    void mailFailureStillCreatesTheAccount() {
        when(authApi.invite(any(), any())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        var out = service.create(null, new CreateUserRequest("c@x.mx", "C", A, UserRole.CONDOMINO, true, null, true, null));
        verify(repo).save(any());
        assertThat(out.invite().sent()).isFalse();
        assertThat(out.accessState()).isEqualTo("INVITED");
    }

    @Test
    void residentFlowCreatesWithoutSendingUntilLinked() {
        var out = service.create(null, new CreateUserRequest("c@x.mx", "C", A, UserRole.CONDOMINO, true, null, false, null));
        verify(authApi, never()).invite(any(), any());
        assertThat(out.invite()).isNull();
        assertThat(out.accessState()).isEqualTo("INVITED");
    }

    @Test
    void legacyTempPasswordStillWorksAndIsNotInvited() {
        var out = service.create(null, new CreateUserRequest("c@x.mx", "C", A, UserRole.CONDOMINO, true, "Una-Clave-Larga-77"));
        verify(authApi).provisionAccount("c@x.mx", "Una-Clave-Larga-77");
        verify(authApi, never()).invite(any(), any());
        assertThat(out.accessState()).isNull();
    }

    @Test
    void resendUsesResidentContextAndMaps502() {
        var up = UserProfile.builder().id("r1").email("r@x.mx").fullName("Rosa").orgAssignments(new ArrayList<>(List.of(
                UserProfile.OrgAssignment.builder().orgId(new ObjectId(A)).role(UserRole.CONDOMINO).status(UserStatus.ACTIVE).build()))).build();
        when(repo.findById("r1")).thenReturn(Optional.of(up));
        when(authApi.invite(eq("r1"), any())).thenReturn(new InviteOutcome(true, new Date(), exp));
        assertThat(service.invite(null, "r1", new InviteRequest("Admin", "Torre Sol", "A-101")).sent()).isTrue();
        var cap = ArgumentCaptor.forClass(AuthApiClient.InviteContext.class);
        verify(authApi).invite(eq("r1"), cap.capture());
        assertThat(cap.getValue().kind()).isEqualTo("RESIDENT");
        assertThat(cap.getValue().unitIdentifier()).isEqualTo("A-101");

        when(authApi.invite(eq("r1"), any())).thenReturn(new InviteOutcome(false, null, null));
        assertThatThrownBy(() -> service.invite(null, "r1", null)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(502));
        when(repo.findById("nope")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.invite(null, "nope", null)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
    }

    @Test
    void getAddsAccessState() {
        var up = UserProfile.builder().id("u1").email("u@x.mx").orgAssignments(new ArrayList<>()).build();
        when(repo.findById("u1")).thenReturn(Optional.of(up));
        when(authApi.accessStates(List.of("u1"))).thenReturn(Map.of("u1", new AccessInfo("u1", "INVITE_EXPIRED", new Date(), exp)));
        assertThat(service.get("u1").accessState()).isEqualTo("INVITE_EXPIRED");
    }
}
