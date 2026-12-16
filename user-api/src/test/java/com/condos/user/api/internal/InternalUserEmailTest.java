package com.condos.user.api.internal;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S3-12 (SEC-06): ruta interna que propaga el cambio de email desde auth-api. */
class InternalUserEmailTest {

    UserProfileRepository repo = mock(UserProfileRepository.class);
    InternalUserController ctl = new InternalUserController(repo);

    private static UserProfile profile(String id, String email) {
        var p = new UserProfile();
        p.id = id;
        p.email = email;
        return p;
    }

    @Test
    void updatesNormalizedEmail() {
        var p = profile("u1", "old@example.com");
        when(repo.findById("u1")).thenReturn(Optional.of(p));
        when(repo.findByEmail("new@example.com")).thenReturn(Optional.empty());
        ctl.changeEmail("u1", new InternalUserController.ChangeEmailReq("  New@Example.com "));
        assertThat(p.email).isEqualTo("new@example.com");
        verify(repo).save(p);
    }

    @Test
    void duplicateIs409AndUnknownIs404AndInvalidIs400() {
        when(repo.findById("u1")).thenReturn(Optional.of(profile("u1", "a@example.com")));
        when(repo.findByEmail("b@example.com")).thenReturn(Optional.of(profile("u2", "b@example.com")));
        assertThatThrownBy(() -> ctl.changeEmail("u1", new InternalUserController.ChangeEmailReq("b@example.com")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThatThrownBy(() -> ctl.changeEmail("nope", new InternalUserController.ChangeEmailReq("c@example.com")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assertThatThrownBy(() -> ctl.changeEmail("u1", new InternalUserController.ChangeEmailReq("sin-arroba")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");
        verify(repo, never()).save(any());
    }
}
