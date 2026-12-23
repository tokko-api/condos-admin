package com.condos.board.report;

import java.time.*;
import java.util.Locale;

/** S8-03: fechas en español y hora de CDMX para el reporte (nunca ISO, "Z" ni "T00:00"). */
public final class SpanishDates {

    public static final ZoneId CDMX = ZoneId.of("America/Mexico_City");
    private static final String[] MONTHS = {"enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto",
            "septiembre", "octubre", "noviembre", "diciembre"};
    private static final String[] SHORT = {"ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic"};

    private SpanishDates() {}

    public static String month(int m) { return MONTHS[m - 1]; }

    /** S11-06: "diciembre 2026". */
    public static String monthYear(YearMonth m) { return month(m.getMonthValue()) + " " + m.getYear(); }

    /** S11-06: "sep 2026". */
    public static String monthYearShort(YearMonth m) { return SHORT[m.getMonthValue() - 1] + " " + m.getYear(); }

    /** "14 dic 2026". */
    public static String shortDate(LocalDate d) {
        return d.getDayOfMonth() + " " + SHORT[d.getMonthValue() - 1] + " " + d.getYear();
    }

    public static String shortDate(Instant i) { return shortDate(LocalDate.ofInstant(i, CDMX)); }

    /** "18 de diciembre de 2026". */
    public static String longDate(LocalDate d) {
        return d.getDayOfMonth() + " de " + month(d.getMonthValue()) + " de " + d.getYear();
    }

    /** "18 dic 2026, 10:42" (CDMX). */
    public static String dateTime(Instant i) {
        var z = i.atZone(CDMX);
        return shortDate(z.toLocalDate()) + ", " + String.format(Locale.ROOT, "%02d:%02d", z.getHour(), z.getMinute());
    }

    /** ¿El periodo es un mes calendario completo? */
    public static boolean isWholeMonth(LocalDate from, LocalDate to) {
        return from.getDayOfMonth() == 1 && YearMonth.from(from).equals(YearMonth.from(to))
                && to.getDayOfMonth() == to.lengthOfMonth();
    }

    /** "1 al 31 de diciembre de 2026", "28 de noviembre al 5 de diciembre de 2026", "14 de diciembre de 2026". */
    public static String period(LocalDate from, LocalDate to) {
        if (from.equals(to)) return longDate(from);
        if (from.getYear() != to.getYear()) return longDate(from) + " al " + longDate(to);
        if (from.getMonthValue() != to.getMonthValue()) {
            return from.getDayOfMonth() + " de " + month(from.getMonthValue()) + " al " + longDate(to);
        }
        return from.getDayOfMonth() + " al " + longDate(to);
    }

    /** "diciembre 2026" (mes completo) o el periodo largo. */
    public static String periodShort(LocalDate from, LocalDate to) {
        return isWholeMonth(from, to) ? month(from.getMonthValue()) + " " + from.getYear() : period(from, to);
    }
}
