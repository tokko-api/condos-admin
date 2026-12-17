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
        for (String bad : new String[]{"corta", "1234567890", "maria.perez2026"}) {
            assertThatThrownBy(() -> svc.create(new CreateReq("maria.perez@example.com", bad)))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        verify(repo, never()).save(any());
        when(encoder.encode(any())).thenReturn("enc");
        assertThat(svc.create(new CreateReq("maria.perez@example.com", "gato verde en la azotea")).email())
                .isEqualTo("maria.perez@example.com");
    }
}
