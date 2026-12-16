package com.condos.board.payment;

/** S3-04: error de validación de datos de pago (400 {message, field}). */
public class PaymentInfoValidationException extends RuntimeException {
    private final String field;

    public PaymentInfoValidationException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String field() {
        return field;
    }
}
