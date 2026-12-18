package com.condos.billing.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Estado de cuenta de una unidad (RN-PAG-05): cargos y pagos, con saldo actual.
 * <p>
 * S3-05: los campos de siempre se mantienen (compatibilidad) y se agregan {@code summary} y la paginación.
 * <b>Cambio intencional:</b> {@code balance} ya no es {@code totalCharged − totalPaid}: es la suma de lo que
 * resta de cada cargo no cancelado (el sobrepago va a {@code creditBalance} y no se resta dos veces, QA-B3), y
 * {@code totalCharged} excluye los cancelados.
 */
public record AccountStatementResponse(
        String unitId,
        String boardId,
        BigDecimal totalCharged,
        BigDecimal totalPaid,
        BigDecimal balance,
        BigDecimal creditBalance, // saldo a favor explícito (excedentes de pagos, ver UnitCredit)
        List<ChargeResponse> charges,
        List<PaymentResponse> payments,
        Summary summary,
        PageInfo chargesPage,
        PageInfo paymentsPage
) {
    /** S6-02 (ARQ-40): el mismo estado de cuenta con los pagos en su vista de condómino. */
    public AccountStatementResponse forResident() {
        return new AccountStatementResponse(unitId, boardId, totalCharged, totalPaid, balance, creditBalance, charges,
                payments == null ? null : payments.stream().map(PaymentResponse::forResident).toList(),
                summary, chargesPage, paymentsPage);
    }

    /** Resumen sin truncar (agregación). Montos escala 2; fechas como instantes UTC. */
    public record Summary(BigDecimal balance, BigDecimal overdue, BigDecimal upcoming, BigDecimal creditBalance,
                          int overdueCount, BigDecimal totalCharged, BigDecimal totalPaid, NextDue nextDue) {}

    /** Cargo no vencido con saldo y el vencimiento más próximo. */
    public record NextDue(String chargeId, String concept, Instant dueDate, BigDecimal remaining) {}

    public record PageInfo(int page, int size, long totalElements, int totalPages) {}
}
