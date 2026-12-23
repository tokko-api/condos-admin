package com.condos.board.finance;

import com.condos.shared.dto.FinancialMonth;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * S11-06 (BE-11.6-2): reporte financiero mensual de un condominio (JSON de la pantalla y fuente del PDF).
 * {@code audience = "residents"}: el SERVIDOR quita el detalle por unidad, el proveedor y los archivos de comprobante
 * (los campos {@code null} no viajan: {@link JsonInclude.Include#NON_NULL}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FinancialReport(BoardRef board, String period, @JsonFormat(pattern = "yyyy-MM-dd") LocalDate cutoffDate,
                              boolean inProgress, String audience, Instant generatedAt, String generatedByName, int unitsActive,
                              FinancialMonth.Income income, Expenses expenses, FinancialMonth.MonthCharges monthCharges,
                              Delinquency delinquency, Balance balance, Boolean canEditOpeningBalance) {

    public static final String ADMIN = "admin";
    public static final String RESIDENTS = "residents";

    public boolean forResidents() {
        return RESIDENTS.equals(audience);
    }

    public record BoardRef(String id, String name) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Expenses(BigDecimal total, int count, int withReceipt, List<FinancialMonth.Category> byCategory,
                           List<ExpenseItem> items) {}

    /** Residentes: sin {@code providerName}, {@code receiptFileId} ni {@code receiptFileName}; solo {@code hasReceipt}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExpenseItem(String id, @JsonFormat(pattern = "yyyy-MM-dd") LocalDate expenseDate, String concept, String category,
                              String providerName, BigDecimal amount, boolean hasReceipt, String receiptFileId,
                              String receiptFileName) {}

    /** Residentes: {@code byUnit} no viaja. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Delinquency(BigDecimal amount, int units, List<FinancialMonth.Aging> aging, List<UnitRow> byUnit) {}

    public record UnitRow(String unitId, String identifier, String ownerName, int charges, BigDecimal amount,
                          @JsonFormat(pattern = "yyyy-MM-dd") LocalDate oldestDueDate) {}

    /**
     * mode: "OPENING" (saldo inicial ≤ inicio del mes → saldo inicial y final del mes), "BEFORE_OPENING" (mes anterior al
     * saldo inicial: "Sin datos antes del …") o "NONE" (sin saldo inicial: acumulado registrado en Condomina).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Balance(String mode, Opening opening, BigDecimal monthOpening, BigDecimal monthClosing,
                          FinancialMonth.Cumulative cumulative) {}

    /** setAt/setByName solo para el personal. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Opening(BigDecimal amount, @JsonFormat(pattern = "yyyy-MM-dd") LocalDate asOf, Instant setAt, String setByName) {}
}
