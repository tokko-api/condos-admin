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
import static org.mockito.Mockito.*;

/** S3-16 (D9): el alta de cuentas también aplica la política de contraseñas. */
class AccountsServiceTest {

    AuthAccountRepository repo = mock(AuthAccountRepository.class);
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    AccountsService svc = new AccountsService(repo, encoder);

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

    /** S4-02: revocar sesiones sube accountVersion (también desde null) y 404 si la cuenta no existe. */
    @Test
    void revokeSessionsBumpsVersion() {
        var acc = new com.condos.auth.accounts.AuthAccount();
        acc.id = "u1";
        acc.accountVersion = 3L;
        when(repo.findById("u1")).thenReturn(java.util.Optional.of(acc));
        assertThat(svc.revokeSessions("u1")).isEqualTo(4L);
        assertThat(svc.currentVersion("u1")).contains(4L);
        acc.accountVersion = null;
        assertThat(svc.revokeSessions("u1")).isEqualTo(2L);
        verify(repo, org.mockito.Mockito.times(2)).save(acc);
        when(repo.findById("nadie")).thenReturn(java.util.Optional.empty());
        assertThatThrownBy(() -> svc.revokeSessions("nadie")).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(svc.currentVersion("nadie")).isEmpty();
    }
}
