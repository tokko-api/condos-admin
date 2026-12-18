package com.condos.billing.api.dto;

import com.condos.billing.model.Payment;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.condos.billing.model.PaymentMethod;
import com.condos.billing.model.ReconciliationStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record PaymentResponse(
        String id,
        String boardId,
        String orgId,
        String unitId,
        List<String> chargeIds,
        BigDecimal amount,
        PaymentMethod method,
        String receiptFileId,
        ReconciliationStatus reconciliationStatus,
        // S6-02 (ARQ-40): identificadores del staff; se omiten del JSON cuando son null (vista del condómino)
        @JsonInclude(JsonInclude.Include.NON_NULL) String reconciledBy,
        Instant reconciledAt,
        Instant reportedAt,
        Instant createdAt,
        Instant updatedAt,
        String rejectionReason, // S5-01
        @JsonInclude(JsonInclude.Include.NON_NULL) String rejectedBy
) {
    /**
     * S6-02 (ARQ-40): vista del condómino. Sin {@code reconciledBy}/{@code rejectedBy} (sub del staff) y con
     * {@code rejectionReason} solo si el pago está REJECTED.
     */
    public PaymentResponse forResident() {
        return new PaymentResponse(id, boardId, orgId, unitId, chargeIds, amount, method, receiptFileId,
                reconciliationStatus, null, reconciledAt, reportedAt, createdAt, updatedAt,
                reconciliationStatus == ReconciliationStatus.REJECTED ? rejectionReason : null, null);
    }

    public static PaymentResponse from(Payment p) {
        return new PaymentResponse(
                p.getId(), p.getBoardId(), p.getOrgId(), p.getUnitId(), p.getChargeIds(), p.getAmount(),
                p.getMethod(), p.getReceiptFileId(), p.getReconciliationStatus(), p.getReconciledBy(),
                p.getReconciledAt(), p.getReportedAt(), p.getCreatedAt(), p.getUpdatedAt(),
                p.getRejectionReason(), p.getRejectedBy()
        );
    }
}
