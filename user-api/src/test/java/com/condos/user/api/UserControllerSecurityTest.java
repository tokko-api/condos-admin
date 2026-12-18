package com.condos.user.api;

import com.condos.user.domain.UserProfileRepository;
import com.condos.user.dto.CreateUserRequest;
import com.condos.user.model.UserRole;
import com.condos.user.security.JwtAuth;
import com.condos.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static com.condos.user.security.JwtAuthManageUserTest.ORG_A;
import static com.condos.user.security.JwtAuthManageUserTest.ORG_B;
import static com.condos.user.security.JwtAuthManageUserTest.user;
import static com.condos.user.security.TestAuth.auth;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Evalúa los @PreAuthorize REALES de UserController con un contexto Spring
 * mínimo (@EnableMethodSecurity + bean "jwtAuth"), sin Boot ni Mongo.
 * AccessDeniedException ≡ 403 (GlobalExceptionHandler); ResponseStatusException 400 ≡ 400.
 */
@SpringJUnitConfig(UserControllerSecurityTest.Cfg.class)
class UserControllerSecurityTest {

    static final String ROOT = "000000000000000000000000";

    @Configuration
    @EnableMethodSecurity
    @Import(UserController.class)
    static class Cfg {
        @Bean
        UserProfileRepository userProfileRepository() { return mock(UserProfileRepository.class); }

        @Bean
        JwtAuth jwtAuth(UserProfileRepository repo) { return new JwtAuth(repo); }

        @Bean
        UserService userService() { return mock(UserService.class); }

        @Bean
        com.condos.user.service.BoardScopeClient boardScopeClient() { return mock(com.condos.user.service.BoardScopeClient.class); }

        @Bean
        com.condos.user.service.SupervisorUserScope supervisorUserScope(JwtAuth j, com.condos.user.service.BoardScopeClient b,
                                                                        UserProfileRepository r) {
            return new com.condos.user.service.SupervisorUserScope(j, b, r);
        }
    }

    @Autowired UserController controller;
    @Autowired UserService service;
    @Autowired UserProfileRepository repo;
    @Autowired com.condos.user.service.BoardScopeClient boardScope;

    @BeforeEach
    void resetMocks() {
        org.mockito.Mockito.reset(service, repo, boardScope);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void loginAs(Authentication a) {
        SecurityContextHolder.getContext().setAuthentication(a);
    }

    private static int status(Throwable t) {
        return ((ResponseStatusException) t).getStatusCode().value();
    }

    // ---------- S1-02: POST /users ----------

    @Test
    void superadminCreatingSuperadminIs400() {
        var root = auth("root", ROOT, "SUPERADMIN");
        loginAs(root);
        var req = new CreateUserRequest("x@x.mx", "X", ORG_A, UserRole.SUPERADMIN, true, null);

        assertThatThrownBy(() -> controller.create(root, req))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST.value()));
        verifyNoInteractions(service);
    }

    @Test
    void adminCreatingSuperadminIsDenied() {
        var admin = auth("me", ORG_A, "ADMINISTRADOR");
        loginAs(admin);
        var req = new CreateUserRequest("x@x.mx", "X", ORG_A, UserRole.SUPERADMIN, true, null);

        assertThatThrownBy(() -> controller.create(admin, req)).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(service);
    }

    @Test
    void adminCreatingSupervisorInOwnOrgIsAllowed() {
        var admin = auth("me", ORG_A, "ADMINISTRADOR");
        loginAs(admin);
        var req = new CreateUserRequest("x@x.mx", "X", ORG_A, UserRole.SUPERVISOR, true, null);

        controller.create(admin, req);
        verify(service).create(any(), any());
    }

    @Test
    void adminCreatingUserInOtherOrgIsDenied() {
        var admin = auth("me", ORG_A, "ADMINISTRADOR");
        loginAs(admin);
        var req = new CreateUserRequest("x@x.mx", "X", ORG_B, UserRole.CONDOMINO, true, null);

        assertThatThrownBy(() -> controller.create(admin, req)).isInstanceOf(AccessDeniedException.class);
    }

    // ---------- S1-02: PUT|PATCH /users/{id}/orgs/{orgId}/role ----------

    @Test
    void exploitSec02SelfPromotionToSuperadminIsBlocked() {
        loginAs(auth("me", ORG_A, "ADMINISTRADOR"));
        when(repo.findById("me")).thenReturn(Optional.of(user("me", ORG_A, UserRole.ADMINISTRADOR)));

        assertThatThrownBy(() -> controller.changeRole("me", ROOT, new Dtos.ChangeRoleRequest("SUPERADMIN"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(AccessDeniedException.class);
        verify(service, never()).changeRole(anyString(), anyString(), anyString());
    }

    @Test
    void superadminAssigningSuperadminIs400() {
        loginAs(auth("root", ROOT, "SUPERADMIN"));

        assertThatThrownBy(() -> controller.changeRole("x", ORG_A, new Dtos.ChangeRoleRequest("SUPERADMIN"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST.value()));
        verify(service, never()).changeRole(anyString(), anyString(), anyString());
    }

    @Test
    void adminOfAChangingRoleInOrgBIsDenied_SEC13() {
        loginAs(auth("me", ORG_A, "ADMINISTRADOR"));
        when(repo.findById("x")).thenReturn(Optional.of(user("x", ORG_B, UserRole.CONDOMINO)));

        assertThatThrownBy(() -> controller.changeRole("x", ORG_B, new Dtos.ChangeRoleRequest("CONDOMINO"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void adminMakingAnotherAdminOrSelfAdministradorIsDenied() {
        loginAs(auth("me", ORG_A, "ADMINISTRADOR"));
        when(repo.findById("x")).thenReturn(Optional.of(user("x", ORG_A, UserRole.ADMINISTRADOR)));
        when(repo.findById("me")).thenReturn(Optional.of(user("me", ORG_A, UserRole.ADMINISTRADOR)));

        assertThatThrownBy(() -> controller.changeRole("x", ORG_A, new Dtos.ChangeRoleRequest("ADMINISTRADOR"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.changeRole("me", ORG_A, new Dtos.ChangeRoleRequest("ADMINISTRADOR"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void adminPromotingOperativoToSupervisorIsAllowed() {
        loginAs(auth("me", ORG_A, "ADMINISTRADOR"));
        when(repo.findById("x")).thenReturn(Optional.of(user("x", ORG_A, UserRole.OPERATIVO)));

        controller.changeRole("x", ORG_A, new Dtos.ChangeRoleRequest("SUPERVISOR"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());
        verify(service).changeRole("x", ORG_A, "SUPERVISOR");
    }

    // ---------- S1-01: PUT/DELETE /users/{id} ----------

    @Test
    void condominoCannotDeleteUsers() {
        var c = auth("c", ORG_A, "CONDOMINO");
        loginAs(c);
        when(repo.findById("x")).thenReturn(Optional.of(user("x", ORG_A, UserRole.CONDOMINO)));

        assertThatThrownBy(() -> controller.delete("x", c)).isInstanceOf(AccessDeniedException.class);
        verify(service, never()).delete(any(), anyString());
    }

    // ---------- S1-03: GET /users y GET /users/{id} ----------

    @Test
    void condominoCannotListUsersOfItsOrg() {
        loginAs(auth("c", ORG_A, "CONDOMINO"));
        assertThatThrownBy(() -> controller.list(ORG_A, null, null, null, auth("c", ORG_A, "CONDOMINO")))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(service);
    }

    @Test
    void operativoListsOwnOrgRestrictedToThatOrg() {
        var op = auth("op", ORG_A, "OPERATIVO");
        loginAs(op);
        controller.list(ORG_A, null, null, null, op);
        verify(service).list(ORG_A, null, null, null, true);
    }

    @Test
    void adminOfACannotListOrgB() {
        var admin = auth("me", ORG_A, "ADMINISTRADOR");
        loginAs(admin);
        assertThatThrownBy(() -> controller.list(ORG_B, null, null, null, admin))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(service);
    }

    @Test
    void listWithoutOrgIdIs400ForNonSuperadmin() {
        var admin = auth("me", ORG_A, "ADMINISTRADOR");
        loginAs(admin);
        assertThatThrownBy(() -> controller.list(null, null, null, null, admin))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST.value()));
        verifyNoInteractions(service);
    }

    @Test
    void superadminCanListEverythingWithoutOrgId() {
        var root = auth("root", ROOT, "SUPERADMIN");
        loginAs(root);
        controller.list(null, null, null, null, root);
        verify(service).list(null, null, null, null, false);
    }

    @Test
    void adminOfACannotGetUserOfB() {
        loginAs(auth("me", ORG_A, "ADMINISTRADOR"));
        when(repo.findById("x")).thenReturn(Optional.of(user("x", ORG_B, UserRole.CONDOMINO)));
        assertThatThrownBy(() -> controller.get("x", SecurityContextHolder.getContext().getAuthentication())).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void userCanGetSelfAndAdminCanGetOwnOrgUser() {
        loginAs(auth("x", ORG_A, "CONDOMINO"));
        controller.get("x", SecurityContextHolder.getContext().getAuthentication());
        loginAs(auth("me", ORG_A, "ADMINISTRADOR"));
        when(repo.findById("y")).thenReturn(Optional.of(user("y", ORG_A, UserRole.CONDOMINO)));
        controller.get("y", SecurityContextHolder.getContext().getAuthentication());
        verify(service, times(2)).get(anyString());
    }

    // ---------- S1-12 (a): SUPERVISOR gestiona OPERATIVOS de su org ----------

    @Test
    void supervisorCreatesOperativoButNotSupervisor() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        controller.create(sup, new CreateUserRequest("op@x.mx", "Op", ORG_A, UserRole.OPERATIVO, true, null));
        verify(service).create(any(), any());
        assertThatThrownBy(() -> controller.create(sup,
                new CreateUserRequest("s@x.mx", "S", ORG_A, UserRole.SUPERVISOR, true, null)))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void supervisorEditsAndArchivesOperativo() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(repo.findById("op")).thenReturn(Optional.of(user("op", ORG_A, UserRole.OPERATIVO)));

        controller.update("op", new Dtos.UpdateUserRequest("Nuevo", null), sup);
        controller.changeStatus("op", ORG_A, new Dtos.ChangeStatusRequest(com.condos.user.model.UserStatus.SUSPENDED), sup);
        controller.changeRole("op", ORG_A, new Dtos.ChangeRoleRequest("CONDOMINO"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());
        controller.delete("op", sup);
        verify(service).delete(any(), eq("op"));
    }

    @Test
    void supervisorCannotManageAdminsOrOtherSupervisors() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(repo.findById("s2")).thenReturn(Optional.of(user("s2", ORG_A, UserRole.SUPERVISOR)));
        when(repo.findById("adm")).thenReturn(Optional.of(user("adm", ORG_A, UserRole.ADMINISTRADOR)));
        when(repo.findById("op")).thenReturn(Optional.of(user("op", ORG_A, UserRole.OPERATIVO)));

        assertThatThrownBy(() -> controller.delete("s2", sup)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.update("adm", new Dtos.UpdateUserRequest("x", null), sup))
                .isInstanceOf(AccessDeniedException.class);
        // no puede promover a un operativo a SUPERVISOR (su propio rango)
        assertThatThrownBy(() -> controller.changeRole("op", ORG_A, new Dtos.ChangeRoleRequest("SUPERVISOR"), org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void supervisorOfOtherOrgCannotTouchOperativo() {
        var sup = auth("sup", ORG_B, "SUPERVISOR");
        loginAs(sup);
        when(repo.findById("op")).thenReturn(Optional.of(user("op", ORG_A, UserRole.OPERATIVO)));
        assertThatThrownBy(() -> controller.delete("op", sup)).isInstanceOf(AccessDeniedException.class);
    }

    // ---------- S7-05 (S7-REV-03): el SUPERVISOR solo ve a los condóminos de sus condominios ----------

    private static com.condos.user.api.Dtos.UserSummary summary(String id, String org, String role) {
        return new com.condos.user.api.Dtos.UserSummary(id, id, id + "@x.mx",
                java.util.List.of(new com.condos.user.api.Dtos.UserSummary.Org(org, role, "ACTIVE")));
    }

    @Test
    void supervisorListSeesStaffAndOnlyResidentsOfItsBoards() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(service.list(ORG_A, null, null, null, true)).thenReturn(java.util.List.of(
                summary("adm", ORG_A, "ADMINISTRADOR"), summary("op", ORG_A, "OPERATIVO"),
                summary("c-mine", ORG_A, "CONDOMINO"), summary("c-other", ORG_A, "CONDOMINO")));
        when(boardScope.residentUserIdsOfSupervisedBoards(eq(ORG_A), eq("sup"), any()))
                .thenReturn(java.util.Set.of("c-mine"));
        var ids = controller.list(ORG_A, null, null, null, sup).stream().map(u -> u.id()).toList();
        assertThat(ids).containsExactly("adm", "op", "c-mine");
    }

    @Test
    void supervisorStaffOnlyListDoesNotCallBoardApi() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(service.list(ORG_A, "OPERATIVO", null, null, true)).thenReturn(java.util.List.of(summary("op", ORG_A, "OPERATIVO")));
        assertThat(controller.list(ORG_A, "OPERATIVO", null, null, sup)).hasSize(1);
        verifyNoInteractions(boardScope);
    }

    @Test
    void supervisorListFailsClosedWhenBoardApiIsDown() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(service.list(ORG_A, null, null, null, true)).thenReturn(java.util.List.of(summary("c", ORG_A, "CONDOMINO")));
        when(boardScope.residentUserIdsOfSupervisedBoards(any(), any(), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> controller.list(ORG_A, null, null, null, sup))
                .satisfies(e -> assertThat(status(e)).isEqualTo(503));
    }

    @Test
    void adminAndOperativeListsAreNotScoped() {
        var adm = auth("adm", ORG_A, "ADMINISTRADOR");
        loginAs(adm);
        when(service.list(ORG_A, null, null, null, true)).thenReturn(java.util.List.of(summary("c", ORG_A, "CONDOMINO")));
        assertThat(controller.list(ORG_A, null, null, null, adm)).hasSize(1);
        verifyNoInteractions(boardScope);
    }

    @Test
    void supervisorGetsResidentOfItsBoardButNotOfOtherBoard() {
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(repo.findById("c-mine")).thenReturn(Optional.of(user("c-mine", ORG_A, UserRole.CONDOMINO)));
        when(repo.findById("c-other")).thenReturn(Optional.of(user("c-other", ORG_A, UserRole.CONDOMINO)));
        when(repo.findById("op")).thenReturn(Optional.of(user("op", ORG_A, UserRole.OPERATIVO)));
        when(boardScope.residentUserIdsOfSupervisedBoards(eq(ORG_A), eq("sup"), any())).thenReturn(java.util.Set.of("c-mine"));
        controller.get("c-mine", sup);
        controller.get("op", sup);
        assertThatThrownBy(() -> controller.get("c-other", sup)).satisfies(e -> assertThat(status(e)).isEqualTo(403));
        verify(service, never()).get("c-other");
    }

    @Test
    void supervisorCannotModifyResidentOfOtherBoard() { // ARQ-39c-b
        var sup = auth("sup", ORG_A, "SUPERVISOR");
        loginAs(sup);
        when(repo.findById("c-other")).thenReturn(Optional.of(user("c-other", ORG_A, UserRole.CONDOMINO)));
        when(boardScope.residentUserIdsOfSupervisedBoards(eq(ORG_A), eq("sup"), any())).thenReturn(java.util.Set.of("c-mine"));
        assertThatThrownBy(() -> controller.update("c-other", new Dtos.UpdateUserRequest("X", null), sup))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> controller.changeStatus("c-other", ORG_A, new Dtos.ChangeStatusRequest(null), sup))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        assertThatThrownBy(() -> controller.delete("c-other", sup))
                .satisfies(e -> assertThat(status(e)).isEqualTo(403));
        verify(service, never()).update(any(), eq("c-other"), any());
        verify(service, never()).changeStatus(eq("c-other"), any(), any());
        verify(service, never()).delete(any(), eq("c-other"));
    }
}
