package com.condos.billing.api.dto;

import jakarta.validation.constraints.NotNull;

/**
 * {@code approve=true} → RECONCILED; {@code approve=false} → REJECTED.
 * S5-01: {@code reason} es obligatorio al rechazar (texto plano 3–300, sin URLs; ver {@code RejectionReason}).
 * Al aprobar se ignora.
 */
public record ReconcilePaymentRequest(
        @NotNull Boolean approve,
        String reason
) {}
