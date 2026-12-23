package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.mail.AuthMailer;
import com.condos.auth.mail.InviteContext;
import com.condos.auth.tokens.AccountTokenService;
import com.condos.auth.tokens.AccountTokenService.Purpose;
import com.condos.auth.tokens.RateLimiter;
import com.mongodb.client.result.UpdateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S12-03: invitar / reenviar (409 si ya activó, 429, sent=false si el correo falla) y estado de acceso. */
class InvitationServiceTest {

    AuthAccountRepository accounts = mock(AuthAccountRepository.class);
    AccountTokenService tokens = mock(AccountTokenService.class);
    RateLimiter limiter = mock(RateLimiter.class);
    AuthMailer mailer = mock(AuthMailer.class);
    MongoTemplate mongo = mock(MongoTemplate.class);
    Clock clock = Clock.fixed(Instant.parse("2026-12-23T12:00:00Z"), ZoneOffset.UTC);
    InvitationService svc = new InvitationService(accounts, tokens, limiter, mailer, mongo, clock);
    final String token = "t".repeat(43);

    @BeforeEach
    void setUp() {
        when(limiter.tryAcquire(anyString(), anyInt(), any())).thenReturn(true);
        when(tokens.issue(anyString(), eq(Purpose.INVITE), any())).thenReturn(token);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(AuthAccount.class))).thenReturn(UpdateResult.acknowledged(1, 1L, null));
    }

    AuthAccount acc(String hash) {
        var a = new AuthAccount();
        a.id = "acc1";
        a.email = "ana@example.invalid";
        a.passwordHash = hash;
        return a;
    }

    @Test
    void invitesWithSanitizedContextAnd72Hours() {
        when(accounts.findById("acc1")).thenReturn(Optional.of(acc(null)));
        var ctx = new AuthAccount.Invite();
        ctx.kind = "RESIDENT";
        ctx.fullName = "Ana López";
        ctx.boardName = "Visita https://phish.example.invalid";   // con ":" → se omite
        ctx.unitIdentifier = "A-101";
        ctx.role = "ROOT";
        var r = svc.invite("acc1", ctx);
        assertThat(r.sent()).isTrue();
        assertThat(r.inviteExpiresAt()).isEqualTo(Date.from(Instant.parse("2026-12-26T12:00:00Z")));
        var cap = ArgumentCaptor.forClass(InviteContext.class);
        verify(mailer).sendInvite(eq("ana@example.invalid"), cap.capture(), eq(token));
        assertThat(cap.getValue().fullName()).isEqualTo("Ana López");
        assertThat(cap.getValue().boardName()).isNull();
        assertThat(cap.getValue().unitIdentifier()).isEqualTo("A-101");
        assertThat(cap.getValue().role()).isNull();
    }

    @Test
    void activeAccountIs409AndAbuseIs429() {
        when(accounts.findById("acc1")).thenReturn(Optional.of(acc("h")));
        assertStatus(() -> svc.invite("acc1", null), HttpStatus.CONFLICT);
        when(accounts.findById("acc2")).thenReturn(Optional.of(acc(null)));
        when(limiter.tryAcquire(eq("invite:acc2"), anyInt(), any())).thenReturn(false);
        assertStatus(() -> svc.invite("acc2", null), HttpStatus.TOO_MANY_REQUESTS);
        when(accounts.findById("nope")).thenReturn(Optional.empty());
        assertStatus(() -> svc.invite("nope", null), HttpStatus.NOT_FOUND);
        verifyNoInteractions(mailer);
    }

    @Test
    void raceWithAcceptanceIs409AndNoTokenIssued() {
        when(accounts.findById("acc1")).thenReturn(Optional.of(acc(null)));
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(AuthAccount.class))).thenReturn(UpdateResult.acknowledged(0, 0L, null));
        assertStatus(() -> svc.invite("acc1", null), HttpStatus.CONFLICT);
        verify(tokens, never()).issue(any(), any(), any());
    }

    @Test
    void mailFailureReturnsSentFalse() {
        when(accounts.findById("acc1")).thenReturn(Optional.of(acc(null)));
        doThrow(new RuntimeException("Mailgun respondió 502")).when(mailer).sendInvite(any(), any(), any());
        assertThat(svc.invite("acc1", null).sent()).isFalse();
    }

    @Test
    void accessStates() {
        var active = acc("h");
        var invited = acc(null);
        invited.id = "i";
        invited.invitedAt = Date.from(Instant.parse("2026-12-22T12:00:00Z"));
        invited.inviteExpiresAt = Date.from(Instant.parse("2026-12-25T12:00:00Z"));
        var expired = acc(null);
        expired.id = "e";
        expired.inviteExpiresAt = Date.from(Instant.parse("2026-12-20T12:00:00Z"));
        when(accounts.findAllById(any())).thenReturn(List.of(active, invited, expired));
        var st = svc.states(List.of("acc1", "i", "e"));
        assertThat(st).extracting(InvitationService.AccessState::accessState).containsExactly("ACTIVE", "INVITED", "INVITE_EXPIRED");
        assertThat(st.get(0).invitedAt()).isNull();
    }

    static void assertStatus(Runnable r, HttpStatus s) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(s));
    }
}
