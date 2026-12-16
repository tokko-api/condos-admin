package com.condos.billing.model;

import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * S2-03 (ARQ-01): abono de un pago conciliado a un cargo. {@code paymentId} es la llave de idempotencia
 * (un pago abona a lo más una vez a cada cargo) y la base de la reversión futura.
 * Invariante del cargo: {@code paidAmount = Σ allocations.amount}.
 */
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor @Builder
public class ChargeAllocation {
    private String paymentId;
    private BigDecimal amount;
    private Instant appliedAt;
}
