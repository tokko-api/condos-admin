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

    static final String BD = "cccccccccccccccccccccccc";
    static final String BD2 = "dddddddddddddddddddddddd";

    @Test
    void expenseReceiptMustBeOfTheBoard() { // S8-02
        assertThatCode(() -> ReceiptKeys.requireExpenseReceipt(A, BD, null)).doesNotThrowAnyException();
        assertThatCode(() -> ReceiptKeys.requireExpenseReceipt(A, BD, "orgs/" + A + "/boards/" + BD + "/expense-receipt/" + UUID + ".png"))
                .doesNotThrowAnyException();
        for (String bad : new String[]{
                "orgs/" + B + "/boards/" + BD + "/expense-receipt/" + UUID + ".png",   // otra org
                "orgs/" + A + "/boards/" + BD2 + "/expense-receipt/" + UUID + ".png",  // otro condominio
                "orgs/" + A + "/expense-receipt/" + UUID + ".png",                     // legada (sin board)
                "orgs/" + A + "/boards/" + BD + "/charge-act/" + UUID + ".png"}) {     // otro propósito
            assertThatThrownBy(() -> ReceiptKeys.requireExpenseReceipt(A, BD, bad)).isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void chargeActMustBeOfTheBoard() { // S8-02
        assertThatCode(() -> ReceiptKeys.requireChargeAct(A, BD, "orgs/" + A + "/boards/" + BD + "/charge-act/" + UUID + ".pdf"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ReceiptKeys.requireChargeAct(A, BD, "orgs/" + A + "/boards/" + BD2 + "/charge-act/" + UUID + ".pdf"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> ReceiptKeys.requireChargeAct(A, BD, "orgs/" + A + "/charge-act/" + UUID + ".pdf"))
                .isInstanceOf(ResponseStatusException.class);
    }
}
