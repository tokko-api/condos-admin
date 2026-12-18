package com.condos.auth.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S4-01 (ARQ-28): con Spring Security 6.5 BCrypt lanza excepción con más de 72 bytes. El encoder de auth-api
 * responde "no coincide" (401 en login) en lugar de propagar la excepción (500).
 */
class PasswordEncoderLimitTest {

    private final org.springframework.security.crypto.password.PasswordEncoder encoder =
            new SecurityConfig().passwordEncoder();

    @Test
    void normalPasswordsStillWork() {
        String hash = encoder.encode("gato verde en la azotea");
        assertThat(encoder.matches("gato verde en la azotea", hash)).isTrue();
        assertThat(encoder.matches("otra cosa distinta", hash)).isFalse();
    }

    @Test
    void longerThan72BytesNeverMatchesAndDoesNotThrow() {
        String limit = "ab".repeat(36);                 // 72 bytes: válido
        String hash = encoder.encode(limit);
        assertThat(encoder.matches(limit, hash)).isTrue();
        assertThat(encoder.matches(limit + "c", hash)).isFalse();      // 73 bytes
        assertThat(encoder.matches("ñ".repeat(40), hash)).isFalse();   // 80 bytes
    }
}
