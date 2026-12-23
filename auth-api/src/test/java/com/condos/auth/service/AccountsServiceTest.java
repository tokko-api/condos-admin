package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.api.InternalAccountsController.CreateReq;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** S3-16 (D9): el alta de cuentas también aplica la política de contraseñas. */
class AccountsServiceTest {

    AuthAccountRepository repo = mock(AuthAccountRepository.class);
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    org.springframework.data.mongodb.core.MongoTemplate mongo = mock(org.springframework.data.mongodb.core.MongoTemplate.class);
    AccountsService svc = new AccountsService(repo, encoder, mongo);

    @Test
    void weakPasswordIsRejectedOnCreate() {
        for (String bad : new String[]{"corta", "1234567890", "maria.perez2026", "ab".repeat(36) + "c"}) {
            assertThatThrownBy(() -> svc.create(new CreateReq("maria.perez@example.com", bad)))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        verify(repo, never()).save(any());
        when(encoder.encode(any())).thenReturn("enc");
        assertThat(svc.create(new CreateReq("maria.perez@example.com", "gato verde en la azotea")).email())
                .isEqualTo("maria.perez@example.com");
    }

    /** S12-03: sin contraseña = cuenta invitada (passwordHash null; el login responde 401 hasta definirla). */
    @Test
    void createWithoutPasswordIsInvitedAccount() {
        var saved = org.mockito.ArgumentCaptor.forClass(com.condos.auth.accounts.AuthAccount.class);
        svc.create(new CreateReq("nueva@example.com", null));
        verify(repo).save(saved.capture());
        assertThat(saved.getValue().passwordHash).isNull();
        assertThat(saved.getValue().accountVersion).isEqualTo(1L);
        verify(encoder, never()).encode(any());
    }

    /** S4-02/S4-05: revocar sesiones sube accountVersion con $inc atómico (también desde null) y 404 si no existe. */
    @Test
    void revokeSessionsBumpsVersionAtomically() {
        var updates = org.mockito.ArgumentCaptor.forClass(org.springframework.data.mongodb.core.query.Update.class);
        var queries = org.mockito.ArgumentCaptor.forClass(org.springframework.data.mongodb.core.query.Query.class);
        var bumped = new com.condos.auth.accounts.AuthAccount();
        bumped.id = "u1";
        bumped.accountVersion = 4L;
        when(mongo.findAndModify(any(), any(), any(), eq(com.condos.auth.accounts.AuthAccount.class))).thenReturn(bumped);

        assertThat(svc.revokeSessions("u1")).isEqualTo(4L);
        verify(mongo).findAndModify(queries.capture(), updates.capture(), any(), eq(com.condos.auth.accounts.AuthAccount.class));
        assertThat(updates.getValue().getUpdateObject().toJson()).contains("$inc").contains("accountVersion");
        assertThat(queries.getValue().getQueryObject().toJson()).contains("u1").contains("$ne");
        verify(repo, never()).save(any());   // ya no se lee-modifica-guarda
        verify(repo, never()).findById(any());
    }

    @Test
    void revokeSessionsOnLegacyNullVersionSetsTwo() {
        var legacy = new com.condos.auth.accounts.AuthAccount();
        legacy.id = "u2";
        legacy.accountVersion = 2L;
        when(mongo.findAndModify(any(), any(), any(), eq(com.condos.auth.accounts.AuthAccount.class)))
                .thenReturn(null)      // no hay accountVersion → el $inc no aplica
                .thenReturn(legacy);   // $set: 2 condicionado a que siga en null
        assertThat(svc.revokeSessions("u2")).isEqualTo(2L);
        var updates = org.mockito.ArgumentCaptor.forClass(org.springframework.data.mongodb.core.query.Update.class);
        verify(mongo, times(2)).findAndModify(any(), updates.capture(), any(), eq(com.condos.auth.accounts.AuthAccount.class));
        assertThat(updates.getAllValues().get(1).getUpdateObject().toJson()).contains("$set").contains("2");
    }

    @Test
    void revokeSessionsUnknownAccountIs404() {
        when(mongo.findAndModify(any(), any(), any(), eq(com.condos.auth.accounts.AuthAccount.class))).thenReturn(null);
        assertThatThrownBy(() -> svc.revokeSessions("nadie")).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        when(repo.findById("nadie")).thenReturn(java.util.Optional.empty());
        assertThat(svc.currentVersion("nadie")).isEmpty();
    }
}
