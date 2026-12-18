package com.condos.billing.api.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/** S5-01: {@code reason} obligatorio con {@code approve=false} (el mismo motivo para todos los pagos). */
public record BulkReconcileRequest(
        @NotEmpty List<String> paymentIds,
        @NotNull Boolean approve,
        String reason
) {}
