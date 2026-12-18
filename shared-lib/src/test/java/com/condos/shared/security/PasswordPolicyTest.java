package com.condos.shared.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** S3-16 (D9): 10+ caracteres, sin comunes ni el correo; sin reglas de composición. */
class PasswordPolicyTest {

    @Test
    void lengthIsTheOnlyCompositionRule() {
        assertThat(PasswordPolicy.violation("corta1", null)).contains(PasswordPolicy.TOO_SHORT);
        assertThat(PasswordPolicy.violation("   nueve99 ", null)).contains(PasswordPolicy.TOO_SHORT);
        assertThat(PasswordPolicy.violation(null, null)).contains(PasswordPolicy.TOO_SHORT);
        assertThat(PasswordPolicy.violation("gato verde en la azotea", null)).isEmpty(); // frase sin números ni símbolos
        assertThat(PasswordPolicy.violation("solominusculas", null)).isEmpty();
    }

    @Test
    void commonAndRepeatedAreRejected() {
        assertThat(PasswordPolicy.violation("1234567890", null)).contains(PasswordPolicy.COMMON);
        assertThat(PasswordPolicy.violation("Contrasena123", null)).contains(PasswordPolicy.COMMON);
        assertThat(PasswordPolicy.violation("QWERTYUIOP", null)).contains(PasswordPolicy.COMMON);
        assertThat(PasswordPolicy.violation("zzzzzzzzzzzz", null)).contains(PasswordPolicy.COMMON);
        assertThat(PasswordPolicy.common()).hasSizeGreaterThan(50).allSatisfy(w -> assertThat(w).isLowerCase());
    }

    @Test
    void emailIsRejected() {
        assertThat(PasswordPolicy.violation("ana.lopez@example.com", "ana.lopez@example.com")).contains(PasswordPolicy.HAS_EMAIL);
        assertThat(PasswordPolicy.violation("soyANA.LOPEZ2026", "ana.lopez@example.com")).contains(PasswordPolicy.HAS_EMAIL);
        assertThat(PasswordPolicy.violation("gato verde azotea", "al@example.com")).isEmpty(); // parte local < 3
    }
    /** QA ronda 2 (mutante vivo MIN=9): el borde es exactamente 10 caracteres, contados tras recortar espacios. */
    @Test
    void boundaryIsExactlyTenAfterTrim() {
        assertThat(PasswordPolicy.violation("gatoverde", null)).contains(PasswordPolicy.TOO_SHORT);   // 9
        assertThat(PasswordPolicy.violation("  gatoverde  ", null)).contains(PasswordPolicy.TOO_SHORT); // 9 tras trim
        assertThat(PasswordPolicy.violation("gatoverdes", null)).isEmpty();                          // 10
    }

    /** S4-01 (ARQ-28): el máximo es de 72 BYTES UTF-8 (límite de BCrypt), no de caracteres. */
    @Test
    void maxIsSeventyTwoUtf8Bytes() {
        assertThat(PasswordPolicy.violation("ab".repeat(36), null)).isEmpty();                         // 72 bytes
        assertThat(PasswordPolicy.violation("ab".repeat(36) + "c", null)).contains(PasswordPolicy.TOO_LONG); // 73
        assertThat(PasswordPolicy.violation("añ".repeat(24), null)).isEmpty();                         // 48 chars = 72 bytes
        assertThat(PasswordPolicy.violation("añ".repeat(24) + "a", null)).contains(PasswordPolicy.TOO_LONG); // 49 chars = 73 bytes
        assertThat(PasswordPolicy.violation("gato verde " + "\uD83D\uDE00".repeat(16), null))
                .contains(PasswordPolicy.TOO_LONG);                                                    // 11 + 64 bytes
        assertThat(PasswordPolicy.exceedsMaxBytes(null)).isFalse();
    }
}
