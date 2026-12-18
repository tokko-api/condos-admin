package com.condos.board.model;

import java.time.Instant;

/**
 * S3-04: datos de pago del condominio (subdocumento de {@link Board}; {@code null} = no configurado).
 * Solo se escribe por {@code PUT /boards/{id}/payment-info}; no forma parte de BoardResponse.
 */
public class PaymentInfo {
    public String bankName;
    public String accountHolder;
    public String clabe;
    public String instructions;
    public Instant updatedAt;
    public String updatedBy; // sub del JWT
}
