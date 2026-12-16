package com.condos.billing.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S2-04: billing exige el prefijo emitido por board-api en receiptFileId. */
class ReceiptKeysTest {
    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final String U = "111111111111111111111111";
    static final String U2 = "222222222222222222222222";
    static final String UUID = "0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f";

    @Test
    void paymentReceipt() {
        assertThatCode(() -> ReceiptKeys.requirePaymentReceipt(A, U, null)).doesNotThrowAnyException();
        assertThatCode(() -> ReceiptKeys.requirePaymentReceipt(A, U, "orgs/" + A + "/payment-receipt/" + U + "/" + UUID + ".pdf"))
                .doesNotThrowAnyException();
        for (String bad : new String[]{
                "orgs/" + B + "/payment-receipt/" + U + "/" + UUID + ".pdf",     // otra org
                "orgs/" + A + "/payment-receipt/" + U2 + "/" + UUID + ".pdf",    // otra unidad
                "orgs/" + A + "/expense-receipt/" + UUID + ".pdf",               // otro propósito
                "payments/" + A + "/" + U + "/recibo.pdf",                         // key legada armada en el cliente
                "orgs/" + A + "/payment-receipt/" + U + "/../x.pdf"}) {
            assertThatThrownBy(() -> ReceiptKeys.requirePaymentReceipt(A, U, bad)).isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void expenseReceipt() {
        assertThatCode(() -> ReceiptKeys.requireExpenseReceipt(A, "orgs/" + A + "/expense-receipt/" + UUID + ".png"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ReceiptKeys.requireExpenseReceipt(A, "orgs/" + B + "/expense-receipt/" + UUID + ".png"))
                .isInstanceOf(ResponseStatusException.class);
    }
}
