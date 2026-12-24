package com.condos.auth.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.mail.AuthMailer;
import com.condos.auth.tokens.AccountTokenService;
import com.condos.auth.tokens.AccountTokenService.Purpose;
import com.condos.auth.tokens.AccountTokenService.TokenDoc;
import com.condos.auth.tokens.RateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S12-02: recuperación sin revelar si el correo existe, token validado antes de consumir, sesiones cerradas. */
class PasswordRecoveryServiceTest {

    AuthAccountRepository accounts = mock(AuthAccountRepository.class);
    AccountTokenService tokens = mock(AccountTokenService.class);
    RateLimiter limiter = mock(RateLimiter.class);
    AuthMailer mailer = mock(AuthMailer.class);
    InvitationService invitations = mock(InvitationService.class);
    AccountsService accountsService = mock(AccountsService.class);
    PasswordAttemptStore attempts = mock(PasswordAttemptStore.class);
    AccountAuditStore audit = mock(AccountAuditStore.class);
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    MongoTemplate mongo = mock(MongoTemplate.class);
    PasswordRecoveryService svc = new PasswordRecoveryService(accounts, tokens, limiter, mailer, invitations,
            accountsService, attempts, audit, encoder, Runnable::run, mongo);

    final String token = "t".repeat(43);
    final String goodPwd = "Tl0ngPassw0rd-Unica";
    ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        when(limiter.tryAcquire(anyString(), anyInt(), any())).thenReturn(true);
        when(encoder.encode(anyString())).thenReturn("hash");
        ((Logger) LoggerFactory.getLogger("ROOT")).addAppender(logs);
        logs.start();
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger("ROOT")).detachAppender(logs);
        // Nunca el token ni el correo completo en los logs.
        logs.list.forEach(e -> assertThat(e.getFormattedMessage()).doesNotContain(token).doesNotContain("ana@example.invalid"));
    }

    AuthAccount account(String hash) {
        var a = new AuthAccount();
        a.id = "acc1";
        a.email = "ana@example.invalid";
        a.passwordHash = hash;
        a.accountVersion = 3L;
        return a;
    }

    @Test
    void forgotSendsResetOnlyForExistingAccountButNeverThrows() {
        when(accounts.findByEmail("ana@example.invalid")).thenReturn(Optional.of(account("h")));
        when(tokens.issue("acc1", Purpose.RESET, PasswordRecoveryService.RESET_TTL)).thenReturn(token);
        svc.forgot("  ANA@example.invalid ", "203.0.113.7");
        verify(mailer).sendPasswordReset("ana@example.invalid", null, token);

        svc.forgot("nadie@example.invalid", "203.0.113.7");      // no existe: misma respuesta, sin correo
        svc.forgot("no-es-correo", "203.0.113.7");
        svc.forgot(null, "203.0.113.7");
        verifyNoMoreInteractions(mailer);
    }

    @Test
    void forgotWithPendingInvitationResendsTheInvitation() {
        var a = account(null);
        a.invitedAt = new Date();
        when(accounts.findByEmail("ana@example.invalid")).thenReturn(Optional.of(a));
        svc.forgot("ana@example.invalid", "203.0.113.7");
        verify(invitations).resendStored(a);
        verify(tokens, never()).issue(anyString(), eq(Purpose.RESET), any());
    }

    @Test
    void forgotMailFailureIsLoggedNotPropagated() {
        when(accounts.findByEmail("ana@example.invalid")).thenReturn(Optional.of(account("h")));
        when(tokens.issue(anyString(), any(), any())).thenReturn(token);
        doThrow(new RuntimeException("Mailgun respondió 500")).when(mailer).sendPasswordReset(any(), any(), any());
        svc.forgot("ana@example.invalid", "203.0.113.7");
        assertThat(logs.list).anyMatch(e -> e.getFormattedMessage().contains("Unhandled exception"));
    }

    @Test
    void forgotRateLimitedByIpAndByEmail() {
        when(limiter.tryAcquire(eq("forgot-ip:203.0.113.7"), anyInt(), any())).thenReturn(false);
        assertStatus(() -> svc.forgot("ana@example.invalid", "203.0.113.7"), HttpStatus.TOO_MANY_REQUESTS);
        when(limiter.tryAcquire(eq("forgot-ip:203.0.113.8"), anyInt(), any())).thenReturn(true);
        when(limiter.tryAcquire(startsWith("forgot-email:"), anyInt(), any())).thenReturn(false);
        assertStatus(() -> svc.forgot("ana@example.invalid", "203.0.113.8"), HttpStatus.TOO_MANY_REQUESTS);
        verifyNoInteractions(mailer);
    }

    @Test
    void resetValidatesPolicyBeforeConsumingAndClosesSessions() {
        when(tokens.peek(token, Purpose.RESET)).thenReturn(Optional.of(new TokenDoc("acc1", Purpose.RESET, new Date())));
        when(accounts.findById("acc1")).thenReturn(Optional.of(account("h")));
        assertStatus(() -> svc.reset(token, "123", "203.0.113.7"), HttpStatus.BAD_REQUEST);
        assertStatus(() -> svc.reset(token, "ana@example.invalid-x1", "203.0.113.7"), HttpStatus.BAD_REQUEST); // contiene el correo
        verify(tokens, never()).consume(any(), any());

        when(tokens.consume(token, Purpose.RESET)).thenReturn(Optional.of(new TokenDoc("acc1", Purpose.RESET, new Date())));
        svc.reset(token, goodPwd, "203.0.113.7");
        verify(mongo).updateFirst(any(Query.class), any(Update.class), eq(AuthAccount.class));
        verify(accountsService).revokeSessions("acc1");
        verify(tokens).invalidateAll("acc1");
        verify(attempts).reset("acc1");
        verify(audit).record(eq("acc1"), eq("acc1"), eq(AccountAuditStore.Action.PASSWORD_RESET), anyString());
    }

    @Test
    void usedExpiredOrUnknownTokenIsTheSame410() {
        when(tokens.peek(any(), any())).thenReturn(Optional.empty());
        assertStatus(() -> svc.reset(token, goodPwd, "ip"), HttpStatus.GONE);
        assertStatus(() -> svc.check(token, "RESET", "ip"), HttpStatus.GONE);
        assertStatus(() -> svc.acceptInvite(token, goodPwd, "2027-01-borrador", "ip"), HttpStatus.GONE);
        // carrera: válido al validar, pero otro lo consumió antes
        when(tokens.peek(token, Purpose.RESET)).thenReturn(Optional.of(new TokenDoc("acc1", Purpose.RESET, new Date())));
        when(accounts.findById("acc1")).thenReturn(Optional.of(account("h")));
        when(tokens.consume(token, Purpose.RESET)).thenReturn(Optional.empty());
        assertStatus(() -> svc.reset(token, goodPwd, "ip"), HttpStatus.GONE);
        verify(accountsService, never()).revokeSessions(any());
    }

    @Test
    void checkReturnsMaskedEmailOnly() {
        var a = account(null);
        a.invite = new AuthAccount.Invite();
        a.invite.orgName = "Admin MX";
        when(tokens.peek(token, Purpose.INVITE)).thenReturn(Optional.of(new TokenDoc("acc1", Purpose.INVITE, new Date())));
        when(accounts.findById("acc1")).thenReturn(Optional.of(a));
        var out = svc.check(token, "INVITE", "ip");
        assertThat(out).containsEntry("emailMasked", "a***@example.invalid").containsEntry("orgName", "Admin MX")
                .doesNotContainKey("email");
        assertThat(out.toString()).doesNotContain("ana@");
        assertStatus(() -> svc.check(token, "OTRO", "ip"), HttpStatus.BAD_REQUEST);
    }

    @Test
    void acceptInviteRequiresPrivacyAndStoresIt() {
        assertStatus(() -> svc.acceptInvite(token, goodPwd, null, "ip"), HttpStatus.BAD_REQUEST);
        assertStatus(() -> svc.acceptInvite(token, goodPwd, "<x>", "ip"), HttpStatus.BAD_REQUEST);
        // S12-06 (S12-REV-02): una versión bien formada pero que no es la vigente -> 409 (sin consumir el enlace)
        assertStatus(() -> svc.acceptInvite(token, goodPwd, "2026-01-anterior", "ip"), HttpStatus.CONFLICT);
        var a = account(null);
        when(tokens.peek(token, Purpose.INVITE)).thenReturn(Optional.of(new TokenDoc("acc1", Purpose.INVITE, new Date())));
        when(tokens.consume(token, Purpose.INVITE)).thenReturn(Optional.of(new TokenDoc("acc1", Purpose.INVITE, new Date())));
        when(accounts.findById("acc1")).thenReturn(Optional.of(a));
        assertThat(svc.acceptInvite(token, goodPwd, "2027-01-borrador", "ip")).isEqualTo("ana@example.invalid");
        var cap = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), cap.capture(), eq(AuthAccount.class));
        assertThat(cap.getValue().toString()).contains("privacyAcceptedVersion").contains("2027-01-borrador").contains("passwordHash");
        // ya activa → 410 (el enlace no sirve)
        a.passwordHash = "h";
        assertStatus(() -> svc.acceptInvite(token, goodPwd, "2027-01-borrador", "ip"), HttpStatus.GONE);
    }

    @Test
    void masksEmail() {
        assertThat(PasswordRecoveryService.mask("jorge@gmail.com")).isEqualTo("j***@gmail.com");
        assertThat(PasswordRecoveryService.mask("@x")).isEqualTo("***");
    }

    static void assertStatus(Runnable r, HttpStatus s) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(s));
    }
}
