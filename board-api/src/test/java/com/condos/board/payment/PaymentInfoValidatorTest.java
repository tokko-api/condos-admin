package com.condos.board.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/** S3-04 (criterios de Seguridad 3, QA-S3-04i/k): validación del servidor y rechazo de campos desconocidos. */
class PaymentInfoValidatorTest {

    static final String OK_CLABE = "012180000000000015";

    static PaymentInfoRequest req(String bank, String holder, String clabe, String instr) {
        return new PaymentInfoRequest(bank, holder, clabe, instr);
    }

    static void invalid(PaymentInfoRequest r, String field) {
        assertThatThrownBy(() -> PaymentInfoValidator.validate(r)).isInstanceOfSatisfying(PaymentInfoValidationException.class,
                e -> assertThat(e.field()).isEqualTo(field));
    }

    @Test
    void validRequest() {
        assertThatCode(() -> PaymentInfoValidator.validate(req("BBVA México", "Condominio Los Arcos A.C.", OK_CLABE,
                "Usa tu referencia en el concepto.\nGracias."))).doesNotThrowAnyException();
        assertThatCode(() -> PaymentInfoValidator.validate(req("BBVA", "AB", OK_CLABE, null))).doesNotThrowAnyException();
    }

    @Test
    void clabeMessageIsGeneric() {
        assertThatThrownBy(() -> PaymentInfoValidator.validate(req("BBVA", "Titular", "012180000000000016", null)))
                .hasMessage("La CLABE no es válida");
        invalid(req("BBVA", "Titular", "000000000000000000", null), "clabe");
        invalid(req("BBVA", "Titular", null, null), "clabe");
    }

    @Test
    void namesAreBoundedAndWithoutMarkup() {
        invalid(req("B", "Titular", OK_CLABE, null), "bankName");
        invalid(req("x".repeat(121), "Titular", OK_CLABE, null), "bankName");
        invalid(req("BBVA", "<b>Titular</b>", OK_CLABE, null), "accountHolder");
        invalid(req("BBVA", "Titu\u0007lar", OK_CLABE, null), "accountHolder");
        invalid(req("BBVA", null, OK_CLABE, null), "accountHolder");
    }

    @Test
    void instructionsArePlainTextWithoutLinks() {
        invalid(req("BBVA", "Titular", OK_CLABE, "x".repeat(501)), "instructions");
        for (String url : new String[]{"Paga en https://pagos.example", "visita www.pago.mx", "entra a pagos-rapidos.com/x", "bit.ly/abc"}) {
            invalid(req("BBVA", "Titular", OK_CLABE, url), "instructions");
        }
        // HTML y fórmulas se guardan como texto (la UI los muestra escapados)
        assertThatCode(() -> PaymentInfoValidator.validate(req("BBVA", "Titular", OK_CLABE, "<script>alert(1)</script> =HYPERLINK(\"x\")")))
                .doesNotThrowAnyException();
        assertThatCode(() -> PaymentInfoValidator.validate(req("BBVA", "Titular", OK_CLABE, "x".repeat(500)))).doesNotThrowAnyException();
    }

    @Test
    void unknownFieldsAreRejected() {
        var om = new ObjectMapper().configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        assertThatThrownBy(() -> om.readValue("{\"clabe\":\"" + OK_CLABE + "\",\"orgId\":\"B\"}", PaymentInfoRequest.class))
                .hasRootCauseInstanceOf(PaymentInfoValidationException.class);
        assertThatThrownBy(() -> om.readValue("{\"updatedBy\":\"otro\"}", PaymentInfoRequest.class))
                .hasRootCauseInstanceOf(PaymentInfoValidationException.class);
    }

    @Test
    void reference() {
        assertThat(PaymentReference.of("Torre A-302", "u1")).isEqualTo("TORRE A-302");
        assertThat(PaymentReference.of("Depto 4B", "u1")).isEqualTo("DEPTO 4B");
        assertThat(PaymentReference.of("  Casa   Ñandú #12 ", "u1")).isEqualTo("CASA NANDU 12");
        assertThat(PaymentReference.of("x".repeat(60), "u1")).hasSize(40);
        assertThat(PaymentReference.of(null, "64f0aa11bb22cc33dd44ee55")).isEqualTo("UNIDAD-44EE55");
        assertThat(PaymentReference.of("###", "abc")).isEqualTo("UNIDAD-ABC");
    }
}
