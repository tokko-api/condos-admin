package com.condos.board.files;

import java.util.Arrays;
import java.util.Optional;

/** S2-04 (SEC-04): propósitos cerrados de un archivo. El valor en la key es {@link #wire()}. */
public enum FilePurpose {
    PAYMENT_RECEIPT("payment-receipt"),
    EXPENSE_RECEIPT("expense-receipt"),
    ANNOUNCEMENT("announcement"),
    TASK_ATTACHMENT("task-attachment"),
    CHARGE_ACT("charge-act");

    private final String wire;

    FilePurpose(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static Optional<FilePurpose> fromWire(String value) {
        return Arrays.stream(values()).filter(p -> p.wire.equals(value)).findFirst();
    }
}
