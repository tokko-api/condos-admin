package com.condos.board.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S2-04 / QA-S2-04j/k: formato de key generado por el servidor y regex anclada. */
class FileKeyTest {

    static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String U = "111111111111111111111111";

    @Test
    void generateAndParseRoundTrip() {
        var receipt = FileKey.generate(A, FilePurpose.PAYMENT_RECEIPT, U, "pdf");
        assertThat(receipt.value()).startsWith("orgs/" + A + "/payment-receipt/" + U + "/").endsWith(".pdf");
        assertThat(FileKey.parse(receipt.value())).contains(receipt);

        var task = FileKey.generate(A, FilePurpose.TASK_ATTACHMENT, null, "png");
        assertThat(task.value()).matches("orgs/" + A + "/task-attachment/[0-9a-f-]{36}\\.png");
        assertThat(FileKey.parse(task.value()).orElseThrow().unitId()).isNull();
        assertThat(receipt.value()).startsWith(FileKey.paymentReceiptPrefix(A, U));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa/../bbbbbbbbbbbbbbbbbbbbbbbb/x",
            "orgs%2Fbbbbbbbbbbbbbbbbbbbbbbbb/task-attachment/x",
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa//task-attachment/x",
            "ORGS/aaaaaaaaaaaaaaaaaaaaaaaa/task-attachment/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.png",
            "orgs\\aaaaaaaaaaaaaaaaaaaaaaaa\\task-attachment\\x",
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa/task-attachment/%2e%2e",
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa/payment-receipt/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.pdf",
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa/other/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.pdf",
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa/task-attachment/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.html",
            "orgs/aaaaaaaaaaaaaaaaaaaaaaaa/task-attachment/0b7c1a52-3c1e-1b8a-9f5e-1a2b3c4d5e6f.png",
            "orgs/AAAAAAAAAAAAAAAAAAAAAAAA/task-attachment/0b7c1a52-3c1e-4b8a-9f5e-1a2b3c4d5e6f.png",
            ""
    })
    void invalidKeysAreRejected(String key) {
        assertThat(FileKey.parse(key)).isEmpty();
    }

    @Test
    void tooLongKeyIsRejected() {
        assertThat(FileKey.parse("orgs/" + "a".repeat(600))).isEmpty();
    }

    @Test
    void generateRequiresObjectIds() {
        assertThatThrownBy(() -> FileKey.generate("../x", FilePurpose.TASK_ATTACHMENT, null, "png"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FileKey.generate(A, FilePurpose.PAYMENT_RECEIPT, null, "pdf"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
