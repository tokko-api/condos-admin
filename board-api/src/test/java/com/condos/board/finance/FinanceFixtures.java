package com.condos.board.finance;

import com.condos.shared.dto.FinancialMonth;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** S11-06: reporte financiero del fixture "Torres del Sol" (§9 del diseño) con N unidades con adeudo y E egresos. */
public final class FinanceFixtures {

    private FinanceFixtures() {}

    public static final Instant GEN = Instant.parse("2026-12-18T16:42:00Z"); // 18 dic 2026 10:42 CDMX

    static BigDecimal m(String v) { return new BigDecimal(v); }

    public static FinancialReport report(int delinquentUnits, int expenses, boolean residents) {
        return report(delinquentUnits, expenses, residents, new FinancialReport.Balance("NONE", null, null, null,
                new FinancialMonth.Cumulative("2026-09", m("54000.00"), m("26000.00"), m("28000.00"))));
    }

    public static FinancialReport report(int delinquentUnits, int expenses, boolean residents, FinancialReport.Balance balance) {
        var income = new FinancialMonth.Income(m("30000.00"), 20, List.of(
                new FinancialMonth.Concept("CURRENT_FEES", null, m("24000.00")),
                new FinancialMonth.Concept("ARREARS", null, m("4500.00")),
                new FinancialMonth.Concept("CREDIT", null, m("1500.00"))), new FinancialMonth.Pending(1, m("1500.00")));
        List<FinancialReport.ExpenseItem> items = new ArrayList<>();
        String[][] base = {{"Nómina de vigilancia", "PAYROLL", "12000.00"}, {"Recibo de luz", "SERVICES", "5000.00"},
                {"Recibo de agua", "SERVICES", "4800.00"}, {"Impermeabilización", "MAINTENANCE", "3200.00"}};
        for (int i = 0; i < expenses; i++) {
            String[] b = base[i % 4];
            boolean receipt = i % 4 != 3;
            items.add(new FinancialReport.ExpenseItem("e" + i, LocalDate.of(2026, 12, 1 + i % 28), b[0] + (i >= 4 ? " " + (i + 1) : ""), b[1],
                    residents ? null : "Proveedor Ejemplo", m(b[2]), receipt, residents || !receipt ? null : "r" + i,
                    residents || !receipt ? null : "factura-" + i + ".pdf"));
        }
        var exp = new FinancialReport.Expenses(m("25000.00"), expenses, (int) items.stream().filter(FinancialReport.ExpenseItem::hasReceipt).count(),
                List.of(new FinancialMonth.Category("PAYROLL", m("12000.00"), 1), new FinancialMonth.Category("SERVICES", m("9800.00"), 2),
                        new FinancialMonth.Category("MAINTENANCE", m("3200.00"), 1)), items);
        var mc = new FinancialMonth.MonthCharges(new FinancialMonth.ChargeTotals(20, m("30000.00"), m("24000.00")),
                new FinancialMonth.ChargeTotals(0, m("0.00"), m("0.00")));
        List<FinancialReport.UnitRow> byUnit = null;
        if (!residents) {
            byUnit = new ArrayList<>();
            for (int i = 0; i < delinquentUnits; i++) {
                byUnit.add(new FinancialReport.UnitRow("u" + i, "Casa " + (i + 1), i % 3 == 0 ? null : "Ana López " + (i + 1),
                        i == 0 ? 2 : 1, i == 0 ? m("3000.00") : m("1500.00"), LocalDate.of(2026, i == 0 ? 11 : 12, 10)));
            }
        }
        var del = new FinancialReport.Delinquency(m("7500.00"), delinquentUnits, List.of(
                new FinancialMonth.Aging("D1_30", 4, m("6000.00")), new FinancialMonth.Aging("D31_60", 1, m("1500.00")),
                new FinancialMonth.Aging("D61_90", 0, m("0.00")), new FinancialMonth.Aging("D90_PLUS", 0, m("0.00"))), byUnit);
        return new FinancialReport(new FinancialReport.BoardRef("b1", "Torres del Sol"), "2026-12", LocalDate.of(2026, 12, 18), true,
                residents ? FinancialReport.RESIDENTS : FinancialReport.ADMIN, GEN, "Ana Ruiz", Math.max(20, delinquentUnits),
                income, exp, mc, del, balance, residents ? null : true);
    }
}
