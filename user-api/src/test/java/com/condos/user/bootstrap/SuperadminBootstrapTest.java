package com.condos.user.bootstrap;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import com.condos.user.service.AuthApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S2-02: QA-S2-02a/b/c/h/i (con repos y cliente fake, sin Mongo ni HTTP). */
@ExtendWith(OutputCaptureExtension.class)
class SuperadminBootstrapTest {

    static final String EMAIL = "Owner@Example.MX";
    static final String PWD = "Un4-Contrasena-Larga!";

    /** "Base" de user-api en memoria. */
    Map<String, UserProfile> profiles;
    UserProfileRepository repo;
    /** "Base" de auth-api en memoria: email → accountId. */
    Map<String, String> accounts;
    AuthApiClient auth;
    AtomicInteger provisions;

    @BeforeEach
    void setUp() {
        profiles = new HashMap<>();
        accounts = new HashMap<>();
        provisions = new AtomicInteger();
        repo = mock(UserProfileRepository.class);
        when(repo.existsByOrgAssignmentsRole(UserRole.SUPERADMIN)).thenAnswer(i -> profiles.values().stream()
                .anyMatch(p -> p.orgAssignments.stream().anyMatch(a -> a.role == UserRole.SUPERADMIN)));
        when(repo.findById(any())).thenAnswer(i -> Optional.ofNullable(profiles.get(i.<String>getArgument(0))));
        when(repo.save(any())).thenAnswer(i -> { UserProfile p = i.getArgument(0); profiles.put(p.id, p); return p; });

        auth = mock(AuthApiClient.class);
        when(auth.lookupAccountIdByEmail(any())).thenAnswer(i -> Optional.ofNullable(accounts.get(i.<String>getArgument(0))));
        when(auth.provisionAccount(any(), any())).thenAnswer(i -> {
            provisions.incrementAndGet();
            String id = "acc-" + provisions.get();
            accounts.put(i.getArgument(0), id);
            return id;
        });
    }

    private SuperadminBootstrap boot(String email, String pwd) {
        return new SuperadminBootstrap(repo, auth, email, pwd, new long[]{0, 0});
    }

    @Test
    void withoutVariablesDoesNothing() {
        assertThat(boot("", "").bootstrap()).isFalse();
        assertThat(boot(null, null).bootstrap()).isFalse();
        verifyNoInteractions(auth);
        assertThat(profiles).isEmpty();
    }

    @Test
    void firstStartCreatesAccountAndProfileWithSameIdAndSecondStartIsNoop() {
        assertThat(boot(EMAIL, PWD).bootstrap()).isTrue();
        assertThat(boot(EMAIL, PWD).bootstrap()).isFalse();

        assertThat(provisions.get()).isEqualTo(1);
        assertThat(profiles).hasSize(1);
        UserProfile p = profiles.get("acc-1");
        assertThat(p.email).isEqualTo("owner@example.mx");
        assertThat(p.orgAssignments).hasSize(1);
        assertThat(p.orgAssignments.get(0).role).isEqualTo(UserRole.SUPERADMIN);
        assertThat(p.orgAssignments.get(0).orgId).isEqualTo(SuperadminBootstrap.PLATFORM_ORG_ID);
    }

    @Test
    void changingVariablesWhenASuperadminExistsDoesNotCreateAnother() {
        boot(EMAIL, PWD).bootstrap();
        assertThat(boot("otro@example.mx", "Otra-Contrasena-Larga-1").bootstrap()).isFalse();
        assertThat(provisions.get()).isEqualTo(1);
        assertThat(profiles).hasSize(1);
    }

    @Test
    void existingAccountIsNotAdoptedByDefault_S2SEC08() {
        // S2-11: una cuenta ya existente (contraseña elegida por otra persona) NO se convierte en superadmin
        accounts.put("owner@example.mx", "acc-prev");
        assertThatThrownBy(() -> boot(EMAIL, PWD).bootstrap())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOTSTRAP_ADOPT_EXISTING")
                .hasMessageNotContaining(PWD);
        verify(auth, never()).provisionAccount(any(), any());
        verify(auth, times(1)).lookupAccountIdByEmail(any()); // no se reintenta: es una decisión, no una falla de red
        assertThat(profiles).isEmpty();
    }

    @Test
    void crashBetweenAccountAndProfileIsCompletedWithExplicitAdopt() {
        // QA-S2-02h: la cuenta ya existe en auth-api pero no hay perfil → con adopción explícita se completa
        accounts.put("owner@example.mx", "acc-prev");
        var b = new SuperadminBootstrap(repo, auth, EMAIL, PWD, new long[]{0, 0}, true);
        assertThat(b.bootstrap()).isTrue();
        verify(auth, never()).provisionAccount(any(), any()); // tampoco cambia su contraseña
        assertThat(profiles).containsOnlyKeys("acc-prev");
    }

    @Test
    void weakPasswordsFailStartupWithoutLeakingValue() {
        for (String weak : new String[]{"short-pwd", "changeme", "CHANGE-ME", "owner@example.mx"}) {
            assertThatThrownBy(() -> boot(EMAIL, weak).bootstrap())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("BOOTSTRAP_SUPERADMIN_PASSWORD")
                    .hasMessageNotContaining(weak);
        }
        verifyNoInteractions(auth);
    }

    @Test
    void authApiDownDoesNotCrashAndCreatesNothing(CapturedOutput out) {
        when(auth.lookupAccountIdByEmail(any())).thenThrow(new IllegalStateException("connection refused"));
        assertThat(boot(EMAIL, PWD).bootstrap()).isFalse();
        verify(auth, times(3)).lookupAccountIdByEmail(any()); // 1 + 2 reintentos
        verify(auth, never()).provisionAccount(any(), any());
        assertThat(profiles).isEmpty();
        assertThat(out.getAll()).contains("auth-api no respondió").doesNotContain(PWD);
    }

    @Test
    void logsNeverContainPasswordAndEmailIsMasked(CapturedOutput out) {
        boot(EMAIL, PWD).bootstrap();
        boot(EMAIL, PWD).bootstrap();
        assertThat(out.getAll()).doesNotContain(PWD).doesNotContain("owner@example.mx").contains("o***@example.mx");
    }

    @Test
    void maskHandlesEdgeCases() {
        assertThat(SuperadminBootstrap.mask("a@b.mx")).isEqualTo("a***@b.mx");
        assertThat(SuperadminBootstrap.mask("nobody")).isEqualTo("***");
        assertThat(SuperadminBootstrap.mask("")).isEqualTo("<vacío>");
    }
}
