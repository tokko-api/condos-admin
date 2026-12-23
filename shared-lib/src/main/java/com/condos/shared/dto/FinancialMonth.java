package com.condos.shared.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * S11-06 (BE-11.6-1): cifras de UN condominio en UN mes que billing-api calcula para el reporte financiero
 * ({@code GET /internal/billing/boards/{boardId}/financial-month}, solo red interna). board-api las une con el nombre del
 * condominio, las unidades y el saldo inicial, y quita el detalle en la versión para residentes. Montos a escala 2;
 * fechas de negocio en CDMX ({@code LocalDate} como "AAAA-MM-DD" con cualquier ObjectMapper). Contrato compartido para que ambos lados no se desalineen.
 *
 * @param period     "yyyy-MM"
 * @param cutoffDate fecha de corte mostrada: último día del mes cerrado, u hoy si el mes sigue en curso
 * @param fund       movimientos entre el saldo inicial ({@code fundFrom}) y el inicio del mes; null si no se pidió o si el
 *                   saldo inicial es posterior al mes
 */
public record FinancialMonth(String period, @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd") LocalDate cutoffDate, boolean inProgress, Income income, Expenses expenses,
                             MonthCharges monthCharges, Delinquency delinquency, Cumulative cumulative, Fund fund) {

    /** Ingresos cobrados (pagos conciliados en el mes, hasta el corte). Σ byConcept = total. */
    public record Income(BigDecimal total, int payments, List<Concept> byConcept, Pending pendingReconciliation) {}

    /** key: CURRENT_FEES | ARREARS | ADVANCE | EXTRAORDINARY (con concept) | EXTRAORDINARY_OTHER | CREDIT. */
    public record Concept(String key, String concept, BigDecimal amount) {}

    public record Pending(long count, BigDecimal amount) {}

    public record Expenses(BigDecimal total, int count, int withReceipt, List<Category> byCategory, List<Item> items) {}

    public record Category(String category, BigDecimal amount, int count) {}

    public record Item(String id, @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd") LocalDate expenseDate, String concept, String category, String providerName,
                       BigDecimal amount, String receiptFileId, String receiptFileName) {}

    public record MonthCharges(ChargeTotals regular, ChargeTotals extraordinary) {}

    /** collected: lo cobrado de estos cargos hasta el corte (reconstruido con allocations.appliedAt). */
    public record ChargeTotals(int count, BigDecimal billed, BigDecimal collected) {}

    /** aging: siempre las 4 filas D1_30, D31_60, D61_90, D90_PLUS. byUnit: orden monto desc. */
    public record Delinquency(BigDecimal amount, int units, List<Aging> aging, List<UnitDebt> byUnit) {}

    public record Aging(String key, int charges, BigDecimal amount) {}

    public record UnitDebt(String unitId, int charges, BigDecimal amount,
                           @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd") LocalDate oldestDueDate) {}

    /** since: primer mes "yyyy-MM" con movimientos (null si no hay ninguno). */
    public record Cumulative(String since, BigDecimal income, BigDecimal expenses, BigDecimal net) {}

    /** Cobrado y gastado desde {@code from} (saldo inicial) hasta el inicio del mes. */
    public record Fund(@JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd") LocalDate from, BigDecimal income, BigDecimal expenses) {}
}
