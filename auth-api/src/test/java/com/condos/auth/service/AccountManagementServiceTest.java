package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.api.UserApiClient;
import com.condos.auth.api.UserApiClient.OrgAssignment;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S3-12 (SEC-06): QA-S3-12b/c y criterios de seguridad del cambio de contraseña/email. */
class AccountManagementServiceTest {

    AuthAccountRepository accounts = mock(AuthAccountRepository.class);
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    UserApiClient userApi = mock(UserApiClient.class);
    AccountAuditStore audit = mock(AccountAuditStore.class);
    PasswordAttemptStore attempts = mock(PasswordAttemptStore.class);
    BoardScopeClient boards = mock(BoardScopeClient.class);
    com.condos.auth.tokens.AccountTokenService tokens = mock(com.condos.auth.tokens.AccountTokenService.class);
    AccountManagementService svc = new AccountManagementService(accounts, encoder, userApi, audit, attempts, boards, tokens);

    static final String PWD = "gato verde en la azotea"; // frase sin apariencia de secreto (DoD gitleaks)

    static Claims actor(String sub, String... orgRole) {
        List<Map<String, String>> orgs = new ArrayList<>();
        for (int i = 0; i < orgRole.length; i += 2) orgs.add(Map.of("orgId", orgRole[i], "role", orgRole[i + 1]));
        return Jwts.claims().subject(sub).add("orgs", orgs).build();
    }

    static AuthAccount account(String id, String email, Long ver) {
        var a = new AuthAccount();
        a.id = id;
        a.email = email;
        a.accountVersion = ver;
        a.passwordHash = "h";
        return a;
    }

    void targetIn(String id, String... orgRole) {
        List<OrgAssignment> list = new ArrayList<>();
        for (int i = 0; i < orgRole.length; i += 2) list.add(new OrgAssignment(orgRole[i], orgRole[i + 1], "ACTIVE", null));
        when(userApi.getAssignmentsByUserId(id)).thenReturn(Mono.just(list));
    }

    @BeforeEach
    void defaults() {
        when(encoder.encode(anyString())).thenReturn("enc");
        when(attempts.reserve(anyString())).thenReturn(Optional.of(SLOT));
    }

    static final PasswordAttemptStore.Reservation SLOT = new PasswordAttemptStore.Reservation("u1#0", new Date(0));

    private static void assertStatus(Runnable r, HttpStatus st) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(st));
    }

    /** QA-S3-12b: admin en A + condómino en B → 403 sobre el admin de B (password y email). */
    @Test
    void adminInAAndCondominoInBCannotTakeOverAdminOfB() {
        targetIn("admB", "B", "ADMINISTRADOR");
        var a = actor("mix", "A", "ADMINISTRADOR", "B", "CONDOMINO");
        assertStatus(() -> svc.changePasswordOf(a, "admB", PWD, "r"), HttpStatus.FORBIDDEN);
        assertStatus(() -> svc.changeEmailOf(a, "admB", "x@example.com", "r"), HttpStatus.FORBIDDEN);
        verify(accounts, never()).save(any());
        verify(userApi, never()).updateEmail(any(), any());
        verify(tokens, never()).invalidateAll(any());
    }

    /** QA-S3-12b: admin sobre operativo exclusivo de su org → OK, sube versión y audita. */
    @Test
    void adminChangesPasswordOfExclusiveOperativo() {
        targetIn("op1", "A", "OPERATIVO");
        var acc = account("op1", "op@example.com", 3L);
        when(accounts.findById("op1")).thenReturn(Optional.of(acc));
        svc.changePasswordOf(actor("adm", "A", "ADMINISTRADOR"), "op1", PWD, "req-1");
        assertThat(acc.passwordHash).isEqualTo("enc");
        assertThat(acc.accountVersion).isEqualTo(4L);
        verify(audit).record("adm", "op1", AccountAuditStore.Action.PASSWORD, "req-1");
        // S12-06 (S12-REV-05): el restablecimiento manual invalida los enlaces pendientes de la cuenta.
        verify(tokens).invalidateAll("op1");
    }

    /** QA-S3-12b: par (admin sobre admin), objetivo en otra org también, y SUPERADMIN → 403. */
    @Test
    void peerOtherOrgAndSuperadminAreDenied() {
        var adm = actor("adm", "A", "ADMINISTRADOR");
        targetIn("peer", "A", "ADMINISTRADOR");
        assertStatus(() -> svc.changePasswordOf(adm, "peer", PWD, "r"), HttpStatus.FORBIDDEN);
        targetIn("shared", "A", "OPERATIVO", "B", "CONDOMINO");
        assertStatus(() -> svc.changePasswordOf(adm, "shared", PWD, "r"), HttpStatus.FORBIDDEN);
        targetIn("root", "R", "SUPERADMIN");
        assertStatus(() -> svc.changePasswordOf(adm, "root", PWD, "r"), HttpStatus.FORBIDDEN);
        // un supervisor tampoco cambia a un administrador
        targetIn("adm2", "A", "ADMINISTRADOR");
        assertStatus(() -> svc.changePasswordOf(actor("sup", "A", "SUPERVISOR"), "adm2", PWD, "r"), HttpStatus.FORBIDDEN);
        verify(accounts, never()).save(any());
    }

    /** Objetivo inexistente → el mismo 403 (no revela nada); user-api caído → 503 (fail-closed). */
    @Test
    void unknownTargetIs403AndUserApiDownIs503() {
        when(userApi.getAssignmentsByUserId("ghost")).thenReturn(Mono.just(List.of()));
        assertStatus(() -> svc.changePasswordOf(actor("adm", "A", "ADMINISTRADOR"), "ghost", PWD, "r"), HttpStatus.FORBIDDEN);
        when(userApi.getAssignmentsByUserId("op1")).thenReturn(Mono.error(new IllegalStateException("down")));
        assertStatus(() -> svc.changePasswordOf(actor("adm", "A", "ADMINISTRADOR"), "op1", PWD, "r"), HttpStatus.SERVICE_UNAVAILABLE);
        verify(accounts, never()).save(any());
    }

    /** SUPERADMIN cambia a cualquiera (incluido otro SUPERADMIN) sin consultar user-api. */
    @Test
    void superadminCanChangeAnyone() {
        var acc = account("root2", "r2@example.com", null);
        when(accounts.findById("root2")).thenReturn(Optional.of(acc));
        svc.changePasswordOf(actor("root", "R", "SUPERADMIN"), "root2", PWD, "r");
        assertThat(acc.accountVersion).isEqualTo(2L);
        verify(userApi, never()).getAssignmentsByUserId(any());
    }

    /** QA-S3-12c: email sube accountVersion, se propaga a user-api primero; duplicado → 409. */
    @Test
    void emailChangeBumpsVersionPropagatesAndRejectsDuplicates() {
        targetIn("op1", "A", "OPERATIVO");
        var acc = account("op1", "op@example.com", 5L);
        when(accounts.findById("op1")).thenReturn(Optional.of(acc));
        when(accounts.findByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userApi.updateEmail("op1", "new@example.com")).thenReturn(Mono.empty());
        svc.changeEmailOf(actor("adm", "A", "ADMINISTRADOR"), "op1", " New@Example.com ", "r");
        assertThat(acc.email).isEqualTo("new@example.com");
        assertThat(acc.accountVersion).isEqualTo(6L);
        var order = inOrder(userApi, accounts);
        order.verify(userApi).updateEmail("op1", "new@example.com");
        order.verify(accounts).save(acc);
        verify(audit).record("adm", "op1", AccountAuditStore.Action.EMAIL, "r");

        when(accounts.findByEmail("taken@example.com")).thenReturn(Optional.of(account("other", "taken@example.com", 1L)));
        assertStatus(() -> svc.changeEmailOf(actor("adm", "A", "ADMINISTRADOR"), "op1", "taken@example.com", "r"), HttpStatus.CONFLICT);
    }

    /** Si user-api rechaza el email (409), auth-api no cambia nada y responde el mismo error. */
    @Test
    void userApiRejectionLeavesNoPartialState() {
        targetIn("op1", "A", "OPERATIVO");
        var acc = account("op1", "op@example.com", 5L);
        when(accounts.findById("op1")).thenReturn(Optional.of(acc));
        when(accounts.findByEmail(anyString())).thenReturn(Optional.empty());
        when(userApi.updateEmail(any(), any())).thenReturn(Mono.error(
                WebClientResponseException.create(409, "Conflict", null, null, null)));
        assertStatus(() -> svc.changeEmailOf(actor("adm", "A", "ADMINISTRADOR"), "op1", "n@example.com", "r"), HttpStatus.CONFLICT);
        when(userApi.updateEmail(any(), any())).thenReturn(Mono.error(new IllegalStateException("timeout")));
        assertStatus(() -> svc.changeEmailOf(actor("adm", "A", "ADMINISTRADOR"), "op1", "n@example.com", "r"), HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(acc.email).isEqualTo("op@example.com");
        assertThat(acc.accountVersion).isEqualTo(5L);
        verify(accounts, never()).save(any());
        verify(audit, never()).record(any(), any(), any(), any());
    }

    /** PATCH /auth/me/password: con la contraseña actual; 401 si no coincide. */
    @Test
    void ownPasswordRequiresCurrent() {
        var acc = account("u1", "u@example.com", 1L);
        when(accounts.findById("u1")).thenReturn(Optional.of(acc));
        when(encoder.matches("bad", "h")).thenReturn(false);
        when(encoder.matches(eq("good"), anyString())).thenReturn(true);
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "bad", PWD, "r"), HttpStatus.UNAUTHORIZED);
        svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "good", PWD, "r");
        assertThat(acc.accountVersion).isEqualTo(2L);
        verify(audit).record("u1", "u1", AccountAuditStore.Action.PASSWORD, "r");
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "good", " ", "r"), HttpStatus.BAD_REQUEST);
    }

    /** S3-16 (D9): la política aplica en cambios por admin y en /me/password. */
    @Test
    void passwordPolicyIsEnforced() {
        targetIn("op1", "A", "OPERATIVO");
        var acc = account("op1", "operador@example.com", 1L);
        when(accounts.findById("op1")).thenReturn(Optional.of(acc));
        var adm = actor("adm", "A", "ADMINISTRADOR");
        assertThatThrownBy(() -> svc.changePasswordOf(adm, "op1", "corta", "r"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).contains("10 caracteres");
                });
        assertStatus(() -> svc.changePasswordOf(adm, "op1", "1234567890", "r"), HttpStatus.BAD_REQUEST);
        assertStatus(() -> svc.changePasswordOf(adm, "op1", "soyoperador2026", "r"), HttpStatus.BAD_REQUEST);
        // S4-01 (ARQ-28): más de 72 bytes UTF-8 → 400 con mensaje claro (antes de llegar a BCrypt)
        assertThatThrownBy(() -> svc.changePasswordOf(adm, "op1", "gato verde ñandú ".repeat(5), "r"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).contains("72 bytes");
                });
        verify(accounts, never()).save(any());

        var me = account("u1", "u@example.com", 1L);
        when(accounts.findById("u1")).thenReturn(Optional.of(me));
        when(encoder.matches(eq("actual"), anyString())).thenReturn(true);
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "actual", "qwertyuiop", "r"), HttpStatus.BAD_REQUEST);
        // la nueva igual a la actual → 400
        when(encoder.matches(eq(PWD), anyString())).thenReturn(true);
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "actual", PWD, "r"), HttpStatus.BAD_REQUEST);
    }

    /** S3-SEC-04 / S6-04 / S6-05: se reserva ANTES de verificar; fallo → la reserva queda; sin ranura → 429 sin
     *  tocar la cuenta; actual correcta → se libera (aunque la nueva sea inválida); éxito → se reinicia. */
    @Test
    void ownPasswordAttemptsAreLimited() {
        when(accounts.findById("u1")).thenReturn(Optional.of(account("u1", "u@example.com", 1L)));
        when(encoder.matches(eq("mala"), anyString())).thenReturn(false);
        when(encoder.matches(eq("buena"), anyString())).thenReturn(true);
        when(encoder.encode(anyString())).thenReturn("h");
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "mala", PWD, "r"), HttpStatus.UNAUTHORIZED);
        var order = inOrder(attempts, encoder);
        order.verify(attempts).reserve("u1");
        order.verify(encoder).matches(eq("mala"), anyString());
        verify(attempts, never()).release(any());

        when(attempts.reserve("u1")).thenReturn(Optional.empty());
        clearInvocations(accounts, encoder);
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "buena", PWD, "r"), HttpStatus.TOO_MANY_REQUESTS);
        verifyNoInteractions(accounts, encoder);

        when(attempts.reserve("u1")).thenReturn(Optional.of(SLOT));
        assertStatus(() -> svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "buena", "corta", "r"), HttpStatus.BAD_REQUEST);
        verify(attempts).release(SLOT);
        verify(attempts, never()).reset(any());

        when(encoder.matches(eq(PWD), anyString())).thenReturn(false);
        svc.changeOwnPassword(actor("u1", "A", "CONDOMINO"), "buena", PWD, "r");
        verify(attempts, times(2)).release(SLOT);
        verify(attempts).reset("u1");
    }

    /** Sin sub en el token → 401 sin reservar nada. */
    @Test
    void ownPasswordWithoutSubIs401() {
        assertStatus(() -> svc.changeOwnPassword(Jwts.claims().build(), "x", PWD, "r"), HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(attempts, accounts);
    }

    // ---- S10-01 (ARQ-63): alcance del SUPERVISOR sobre condóminos ----

    /** Supervisor sobre un condómino de otro condominio de su org → 403 en contraseña y correo, sin cambios. */
    @Test
    void supervisorCannotChangeForeignCondomino() {
        targetIn("ajeno", "A", "CONDOMINO");
        when(boards.residentUserIdsOfSupervisedBoards(eq("A"), eq("sup"), any())).thenReturn(Set.of("suyo"));
        var s = actor("sup", "A", "SUPERVISOR");
        assertStatus(() -> svc.changePasswordOf(s, "ajeno", PWD, "r"), HttpStatus.FORBIDDEN);
        assertStatus(() -> svc.changeEmailOf(s, "ajeno", "x@example.com", "r"), HttpStatus.FORBIDDEN);
        verify(accounts, never()).save(any());
        verify(userApi, never()).updateEmail(any(), any());
    }

    /** Supervisor sobre un condómino con acceso a una unidad de su condominio → se permite. */
    @Test
    void supervisorChangesOwnCondomino() {
        targetIn("suyo", "A", "CONDOMINO");
        when(boards.residentUserIdsOfSupervisedBoards(eq("A"), eq("sup"), any())).thenReturn(Set.of("suyo"));
        when(accounts.findById("suyo")).thenReturn(Optional.of(account("suyo", "s@example.com", 1L)));
        svc.changePasswordOf(actor("sup", "A", "SUPERVISOR"), "suyo", PWD, "r");
        verify(accounts).save(argThat(a -> "enc".equals(a.passwordHash)));
    }

    /** S10-05 (S10-REV-03): SUPERVISOR + OPERATIVO en la misma org sigue acotado; con ADMINISTRADOR no. */
    @Test
    void supervisorAlsoOperativoIsStillScoped() {
        targetIn("ajeno", "A", "CONDOMINO");
        when(boards.residentUserIdsOfSupervisedBoards(eq("A"), eq("sup"), any())).thenReturn(Set.of("suyo"));
        var s = actor("sup", "A", "SUPERVISOR", "A", "OPERATIVO");
        assertStatus(() -> svc.changePasswordOf(s, "ajeno", PWD, "r"), HttpStatus.FORBIDDEN);
        assertStatus(() -> svc.changeEmailOf(s, "ajeno", "x@example.com", "r"), HttpStatus.FORBIDDEN);
        verify(accounts, never()).save(any());
        when(accounts.findById("ajeno")).thenReturn(Optional.of(account("ajeno", "a@example.com", 1L)));
        svc.changePasswordOf(actor("adm", "A", "ADMINISTRADOR", "A", "SUPERVISOR"), "ajeno", PWD, "r");
        verify(accounts).save(argThat(a -> "enc".equals(a.passwordHash)));
    }

    /** board-api caído → 503 (fail-closed) y nada cambia. */
    @Test
    void supervisorScopeUnavailableIs503() {
        targetIn("suyo", "A", "CONDOMINO");
        when(boards.residentUserIdsOfSupervisedBoards(any(), any(), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        assertStatus(() -> svc.changePasswordOf(actor("sup", "A", "SUPERVISOR"), "suyo", PWD, "r"),
                HttpStatus.SERVICE_UNAVAILABLE);
        verify(accounts, never()).save(any());
    }

    /** Administrador y supervisor sobre staff (OPERATIVO): sin consulta a board-api. */
    @Test
    void adminAndSupervisorOverStaffDoNotQueryBoards() {
        targetIn("c1", "A", "CONDOMINO");
        when(accounts.findById("c1")).thenReturn(Optional.of(account("c1", "c@example.com", 1L)));
        svc.changePasswordOf(actor("adm", "A", "ADMINISTRADOR"), "c1", PWD, "r");
        targetIn("op", "A", "OPERATIVO");
        when(accounts.findById("op")).thenReturn(Optional.of(account("op", "o@example.com", 1L)));
        svc.changePasswordOf(actor("sup", "A", "SUPERVISOR"), "op", PWD, "r");
        verifyNoInteractions(boards);
    }
}
