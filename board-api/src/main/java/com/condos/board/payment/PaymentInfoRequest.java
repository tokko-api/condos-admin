package com.condos.board.payment;

import com.fasterxml.jackson.annotation.JsonAnySetter;

/**
 * S3-04: cuerpo de {@code PUT /boards/{id}/payment-info}. Rechaza cualquier campo desconocido (p. ej.
 * {@code orgId}, {@code updatedBy}): no hay asignación masiva. La validación de contenido la hace
 * {@link PaymentInfoValidator} para dar el mensaje por campo.
 */
public class PaymentInfoRequest {
    public String bankName;
    public String accountHolder;
    public String clabe;
    public String instructions;

    public PaymentInfoRequest() {}

    public PaymentInfoRequest(String bankName, String accountHolder, String clabe, String instructions) {
        this.bankName = bankName;
        this.accountHolder = accountHolder;
        this.clabe = clabe;
        this.instructions = instructions;
    }

    @JsonAnySetter
    public void unknown(String field, Object value) {
        throw new PaymentInfoValidationException(field, "Campo no permitido");
    }
}
