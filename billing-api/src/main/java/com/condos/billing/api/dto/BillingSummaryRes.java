package com.condos.billing.api.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * S5-01 (S3-08): resumen de cobranza de la organización para el panel del administrador.
 * <ul>
 *   <li>{@code collected}: pagos RECONCILED con {@code reconciledAt} dentro del mes (CDMX).
 *       {@code collectedPrevious}: lo mismo del mes anterior (para el delta del KPI).</li>
 *   <li>{@code outstanding}: Σ saldo de cargos vivos con {@code period ≤ p}; {@code unitsWithBalance}: unidades con saldo.</li>
 *   <li>{@code delinquencyRate}: saldo vencido ÷ monto de cargos vivos con saldo × 100, 1 decimal.</li>
 *   <li>{@code pendingReconciliation}: pagos PENDING (cantidad y monto), sin filtro de periodo.</li>
 *   <li>{@code byBoard}: por condominio; el nombre lo une el frontend con {@code GET /board/boards}.</li>
 * </ul>
 */
public record BillingSummaryRes(
        String period,
        BigDecimal collected,
        BigDecimal collectedPrevious,
        BigDecimal outstanding,
        int unitsWithBalance,
        double delinquencyRate,
        PendingReconciliation pendingReconciliation,
        List<BoardSummary> byBoard
) {
    public record PendingReconciliation(long count, BigDecimal amount) {}

    /**
     * {@code pendingPayments}: pagos por conciliar del condominio (S5-02: el panel lleva a la cobranza del
     * condominio que tiene pagos por revisar).
     */
    public record BoardSummary(String boardId, int units, double collectionRate, int delinquentUnits,
                               long pendingPayments) {}
}
