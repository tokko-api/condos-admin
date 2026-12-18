package com.condos.billing.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S5-01: motivo de rechazo obligatorio, texto plano de 3–300 caracteres y sin URLs. */
class RejectionReasonTest {

    @Test
    void validReasonIsTrimmed() {
        assertThat(RejectionReason.validate("  El monto no coincide con el depósito.\nRevisa tu banco.  "))
                .isEqualTo("El monto no coincide con el depósito.\nRevisa tu banco.");
        assertThat(RejectionReason.validate("abc")).isEqualTo("abc");
        assertThat(RejectionReason.validate("a".repeat(300))).hasSize(300);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", "ab", "  ab  "})
    void missingOrShortIs400(String r) {
        assertBad(r);
    }

    @Test
    void tooLongIs400() {
        assertBad("a".repeat(301));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ver https://example.test/x", "entra a www.ejemplo.test", "paga en pago-falso.com",
            "javascript://algo", "ftp://x"})
    void urlsAre400(String r) {
        assertBad(r);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<b>no</b> coincide", "texto\u0000raro", "a > b"})
    void markupAndControlCharsAre400(String r) {
        assertBad(r);
    }

    @ParameterizedTest
    @ValueSource(strings = {"motivo \u202Emoc.ofni", "pago-falso\u200B.com", "sin\u2066 aislar"})
    void invisibleFormatCharsAre400(String r) {
        assertBad(r);
    }

    private static void assertBad(String r) {
        assertThatThrownBy(() -> RejectionReason.validate(r))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(400));
    }
}
