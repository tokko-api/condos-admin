package com.condos.board.report;

import com.condos.board.finance.FinancialReport;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.YearMonth;
import java.util.Locale;
import java.util.Map;

/**
 * S11-06: textos en español del reporte financiero, idénticos a los de la pantalla ({@code lib/financeReport.ts} y
 * {@code expenseCategoryLabel}). Nunca enums, ids ni ISO. Dinero "$30,000.00" y negativos "-$1,200.00" (WinAnsi no tiene "−").
 */
public final class FinanceLabels {

    private FinanceLabels() {}

    static final Map<String, String> CATEGORY = Map.of("SERVICES", "Servicios", "SUPPLIERS", "Proveedores", "PAYROLL", "Nómina",
            "MAINTENANCE", "Mantenimiento", "INSURANCE", "Seguros", "OTHER", "Otros");
    static final Map<String, String> AGING = Map.of("D1_30", "1 a 30 días", "D31_60", "31 a 60 días", "D61_90", "61 a 90 días",
            "D90_PLUS", "Más de 90 días");

    public static String category(String c) {
        return c == null ? "Otros" : CATEGORY.getOrDefault(c, "Otros");
    }

    public static String aging(String key) {
        return AGING.getOrDefault(key, "Sin fecha");
    }

    public static String concept(String key, String concept, YearMonth p) {
        return switch (key == null ? "" : key) {
            case "CURRENT_FEES" -> "Cuotas de mantenimiento de " + SpanishDates.monthYear(p);
            case "ARREARS" -> "Adeudos de meses anteriores";
            case "ADVANCE" -> "Cuotas adelantadas";
            case "EXTRAORDINARY" -> "Cuota extraordinaria: " + (concept == null || concept.isBlank() ? "sin concepto" : concept);
            case "EXTRAORDINARY_OTHER" -> "Otras cuotas extraordinarias";
            case "CREDIT" -> "Saldo a favor de unidades";
            default -> "Otros ingresos";
        };
    }

    public static String money(BigDecimal v) {
        BigDecimal x = (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
        var f = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ROOT));
        return (x.signum() < 0 ? "-$" : "$") + f.format(x.abs());
    }

    /** "80.0 %" (1 decimal) o "—" si no hay base. */
    public static String percent1(BigDecimal part, BigDecimal whole) {
        if (whole == null || whole.signum() == 0) return "—";
        return String.format(Locale.ROOT, "%.1f %%", part.multiply(BigDecimal.valueOf(100)).divide(whole, 1, RoundingMode.HALF_UP));
    }

    /** Badge de cobranza de §3.6: ≥ 90 "Bien", 70–89 "Regular", < 70 "Baja". */
    public static String collectionLevel(BigDecimal collected, BigDecimal billed) {
        if (billed == null || billed.signum() == 0) return "";
        double pct = collected.multiply(BigDecimal.valueOf(100)).divide(billed, 1, RoundingMode.HALF_UP).doubleValue();
        return pct >= 90 ? "Bien" : pct >= 70 ? "Regular" : "Baja";
    }

    public static String netLabel(BigDecimal income, BigDecimal expenses) {
        BigDecimal net = income.subtract(expenses);
        if (income.signum() == 0 && expenses.signum() == 0) return "Sin movimientos";
        return net.signum() < 0 ? "Déficit" : "Superávit";
    }

    /** "En diciembre 2026 entraron $30,000.00 y se pagaron $25,000.00: quedaron $5,000.00." */
    public static String sentence(YearMonth p, BigDecimal income, BigDecimal expenses) {
        String m = SpanishDates.monthYear(p);
        if (income.signum() == 0 && expenses.signum() == 0) return "En " + m + " no hubo ingresos ni egresos.";
        BigDecimal net = income.subtract(expenses);
        return "En " + m + " entraron " + money(income) + " y se pagaron " + money(expenses) + ": "
                + (net.signum() < 0 ? "faltaron " + money(net.abs()) : "quedaron " + money(net)) + ".";
    }

    /** "Además hay 1 pago por conciliar por $1,500.00; se contará cuando se concilie." (plural correcto). */
    public static String pendingReconciliation(long n, BigDecimal amount) {
        return n == 1
                ? "Además hay 1 pago por conciliar por " + money(amount) + "; se contará cuando se concilie."
                : "Además hay " + n + " pagos por conciliar por " + money(amount) + "; se contarán cuando se concilien.";
    }

    /** "4 de 20 (20 %)". */
    public static String delinquentUnits(int units, int active) {
        return units + " de " + active + (active > 0 ? " (" + Math.round(units * 100.0 / active) + " %)" : "");
    }

    public static String moreUnits(int k) {
        return k == 1 ? "y 1 unidad más; consúltala en Condomina." : "y " + k + " unidades más; consúltalas en Condomina.";
    }

    public static String moreExpenses(int k) {
        return k == 1 ? "y 1 egreso más; consúltalo en Condomina." : "y " + k + " egresos más; consúltalos en Condomina.";
    }

    public static boolean isResidents(FinancialReport r) {
        return r.forResidents();
    }
}
