package com.condos.board.report;

import com.condos.board.finance.FinanceFixtures;
import com.condos.board.finance.FinancialReport;
import com.condos.shared.dto.FinancialMonth;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S11-06 criterios 13 y 14 (§6 del diseño): carta 612×792, textos en español sin enums, ids, ISO, "null" ni correos;
 * la versión para residentes sin detalle por unidad, proveedores, archivos ni firmas; páginas según la fórmula
 * {@code 1 + (1 + ⌈max(0, U − 21)/35⌉) + (1 + ⌈max(0, E − 33)/35⌉)}; topes con "y k más" en singular y plural.
 */
class FinanceReportPdfTest {

    static PdfReader read(byte[] pdf) throws Exception { return new PdfReader(pdf); }

    static String text(PdfReader r, int page) throws Exception { return new PdfTextExtractor(r).getTextFromPage(page); }

    static String all(PdfReader r) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= r.getNumberOfPages(); i++) sb.append(text(r, i)).append('\n');
        return sb.toString();
    }

    @ParameterizedTest(name = "admin U={0} E={1} → {2} páginas")
    @CsvSource({"4,4,3", "21,33,3", "22,33,4", "21,34,4", "56,68,5", "57,69,7", "0,0,3", "200,300,17", "201,301,17"})
    void pagesFollowTheFormula(int units, int expenses, int pages) throws Exception {
        var r = read(new FinanceReportPdf().render(FinanceFixtures.report(units, expenses, false)));
        assertThat(FinanceReportPdf.expectedPages(units, expenses, false)).isEqualTo(pages);
        assertThat(r.getNumberOfPages()).isEqualTo(pages);
        assertThat(text(r, pages)).contains("Página " + pages + " de " + pages);
    }

    @Test
    void residentsWithFourExpensesHaveThreePages() throws Exception {
        var r = read(new FinanceReportPdf().render(FinanceFixtures.report(4, 4, true)));
        assertThat(r.getNumberOfPages()).isEqualTo(3).isEqualTo(FinanceReportPdf.expectedPages(4, 4, true));
    }

    @Test
    void lastDetailAndAnnexRowsLandWhereTheFormulaSays() throws Exception {
        var r = read(new FinanceReportPdf().render(FinanceFixtures.report(22, 34, false)));
        assertThat(text(r, 2)).contains("Casa 21").doesNotContain("Casa 22");
        assertThat(text(r, 3)).contains("Casa 22");
        assertThat(text(r, 4)).contains("Anexo. Egresos del mes y comprobantes").doesNotContain("Recibo de agua 34");
        assertThat(text(r, 5)).contains("34");
    }

    @Test
    void adminContents() throws Exception {
        byte[] pdf = new FinanceReportPdf().render(FinanceFixtures.report(4, 4, false));
        Files.createDirectories(Path.of("target"));
        Files.write(Path.of("target/finance-report-admin-sample.pdf"), pdf);
        var r = read(pdf);
        assertThat(r.getPageSize(1).getWidth()).isEqualTo(612f);
        assertThat(r.getPageSize(1).getHeight()).isEqualTo(792f);
        String p1 = text(r, 1);
        assertThat(p1).contains("Reporte financiero", "TORRES DEL SOL", "Periodo: 1 al 31 de diciembre de 2026",
                "Cifras al 18 de diciembre de 2026", "Ingresos cobrados", "$30,000.00", "20 pagos conciliados", "3 de 4 con comprobante", "Superávit",
                "Acumulado desde sep 2026", "Sin saldo inicial: solo lo registrado en Condomina.",
                "En diciembre 2026 entraron $30,000.00 y se pagaron $25,000.00: quedaron $5,000.00.",
                "Cuotas de mantenimiento de diciembre 2026", "Adeudos de meses anteriores", "Saldo a favor de unidades",
                "Además hay 1 pago por conciliar por $1,500.00; se contará cuando se concilie.",
                "Nómina", "Servicios", "Mantenimiento", "Elaboró", "Revisó", "Comité de vigilancia", "Generado el", "Página 1 de 3");
        String p2 = text(r, 2);
        assertThat(p2).contains("Torres del Sol · Reporte financiero · diciembre 2026", "Cuotas del mes: generadas y cobradas",
                "80.0 % Regular", "Morosidad al 18 de diciembre de 2026", "4 de 20 (20 %)", "$7,500.00", "1 a 30 días",
                "31 a 60 días", "61 a 90 días", "Más de 90 días", "Detalle por unidad", "Casa 1", "Sin propietario", "Ana López 2");
        String p3 = text(r, 3);
        assertThat(p3).contains("Anexo. Egresos del mes y comprobantes", "Proveedor", "Sí: factura-0.pdf", "No");
        noInternals(all(r));
    }

    @Test
    void residentsContents() throws Exception {
        byte[] pdf = new FinanceReportPdf().render(FinanceFixtures.report(4, 4, true));
        Files.createDirectories(Path.of("target"));
        Files.write(Path.of("target/finance-report-residents-sample.pdf"), pdf);
        String t = all(read(pdf));
        assertThat(t).contains("Reporte financiero", "Versión para residentes", "4 de 20 (20 %)", "Comprobante",
                "El detalle por unidad lo revisa el comité con la administración.");
        assertThat(t).doesNotContain("Proveedor", "Elaboró", "Revisó", "Casa 1", "Ana López", "factura", "Sin propietario");
        // "Detalle por unidad" aparece solo como título con la nota, nunca con la tabla
        assertThat(t).doesNotContain("Vencido desde");
        noInternals(t);
    }

    @Test
    void deficitOpeningBalanceAndCaps() throws Exception {
        var bal = new FinancialReport.Balance("OPENING", new FinancialReport.Opening(new BigDecimal("10000.00"), LocalDate.of(2026, 9, 1), null, null),
                new BigDecimal("34000.00"), new BigDecimal("39000.00"), null);
        String t = all(read(new FinanceReportPdf().render(FinanceFixtures.report(201, 301, false, bal))));
        assertThat(t).contains("Saldo final del mes", "Saldo inicial del mes: $34,000.00", "Saldo final del mes: $39,000.00",
                "y 1 unidad más; consúltala en Condomina.", "y 1 egreso más; consúltalo en Condomina.");
        String t2 = all(read(new FinanceReportPdf().render(FinanceFixtures.report(202, 302, false))));
        assertThat(t2).contains("y 2 unidades más; consúltalas en Condomina.", "y 2 egresos más; consúltalos en Condomina.");
        var before = new FinancialReport.Balance("BEFORE_OPENING", new FinancialReport.Opening(new BigDecimal("-500.00"), LocalDate.of(2027, 1, 1), null, null),
                null, null, null);
        assertThat(text(read(new FinanceReportPdf().render(FinanceFixtures.report(0, 0, false, before))), 1))
                .contains("Sin datos antes del 1 de enero de 2027");
        assertThat(FinanceLabels.sentence(java.time.YearMonth.of(2026, 12), new BigDecimal("30000"), new BigDecimal("31200")))
                .isEqualTo("En diciembre 2026 entraron $30,000.00 y se pagaron $31,200.00: faltaron $1,200.00.");
        assertThat(FinanceLabels.money(new BigDecimal("-1200"))).isEqualTo("-$1,200.00");
        assertThat(FinanceLabels.netLabel(new BigDecimal("30000"), new BigDecimal("31200"))).isEqualTo("Déficit");
        assertThat(FinanceLabels.netLabel(BigDecimal.ZERO, BigDecimal.ZERO)).isEqualTo("Sin movimientos");
        assertThat(FinanceLabels.pendingReconciliation(2, new BigDecimal("3000"))).contains("2 pagos por conciliar por $3,000.00");
    }

    @Test
    void emptyMonthStillHasThreePages() throws Exception {
        var z = new BigDecimal("0.00");
        var empty = new FinancialReport(new FinancialReport.BoardRef("b", "Torres del Sol"), "2026-10", LocalDate.of(2026, 10, 31), false,
                FinancialReport.ADMIN, FinanceFixtures.GEN, "Ana Ruiz", 20,
                new FinancialMonth.Income(z, 0, java.util.List.of(), new FinancialMonth.Pending(0, z)),
                new FinancialReport.Expenses(z, 0, 0, java.util.List.of(), java.util.List.of()),
                new FinancialMonth.MonthCharges(new FinancialMonth.ChargeTotals(0, z, z), new FinancialMonth.ChargeTotals(0, z, z)),
                new FinancialReport.Delinquency(z, 0, java.util.List.of(), java.util.List.of()),
                new FinancialReport.Balance("NONE", null, null, null, new FinancialMonth.Cumulative(null, z, z, z)), true);
        var r = read(new FinanceReportPdf().render(empty));
        assertThat(r.getNumberOfPages()).isEqualTo(3);
        String t = all(r);
        assertThat(t).contains("Cifras al cierre del 31 de octubre de 2026", "En octubre 2026 no hubo ingresos ni egresos.",
                "No hubo pagos conciliados en octubre 2026.", "No se registraron egresos en octubre 2026.",
                "No se generaron cuotas en octubre 2026.", "Ninguna unidad tiene adeudo vencido al 31 de octubre de 2026.",
                "Sin movimientos");
        noInternals(t);
    }

    /** Página 1 en el peor caso (8 conceptos, 6 categorías, pagos por conciliar, saldo inicial, firmas): cabe sin encimarse. */
    @Test
    void worstCaseFirstPageFits() throws Exception {
        var base = FinanceFixtures.report(4, 6, false, new FinancialReport.Balance("OPENING",
                new FinancialReport.Opening(new BigDecimal("10000.00"), LocalDate.of(2026, 9, 1), null, null),
                new BigDecimal("34000.00"), new BigDecimal("39000.00"), null));
        var b = new BigDecimal("1000.00");
        var concepts = java.util.List.of(new FinancialMonth.Concept("CURRENT_FEES", null, b), new FinancialMonth.Concept("ARREARS", null, b),
                new FinancialMonth.Concept("ADVANCE", null, b), new FinancialMonth.Concept("EXTRAORDINARY", "Pintura de fachada", b),
                new FinancialMonth.Concept("EXTRAORDINARY", "Bomba de agua", b), new FinancialMonth.Concept("EXTRAORDINARY", "Portón", b),
                new FinancialMonth.Concept("EXTRAORDINARY_OTHER", null, b), new FinancialMonth.Concept("CREDIT", null, b));
        var cats = java.util.List.of(new FinancialMonth.Category("PAYROLL", b, 1), new FinancialMonth.Category("SERVICES", b, 1),
                new FinancialMonth.Category("MAINTENANCE", b, 1), new FinancialMonth.Category("SUPPLIERS", b, 1),
                new FinancialMonth.Category("INSURANCE", b, 1), new FinancialMonth.Category("OTHER", b, 1));
        var r = new FinancialReport(base.board(), base.period(), base.cutoffDate(), base.inProgress(), base.audience(), base.generatedAt(),
                base.generatedByName(), base.unitsActive(), new FinancialMonth.Income(new BigDecimal("8000.00"), 8, concepts,
                new FinancialMonth.Pending(2, new BigDecimal("3000.00"))),
                new FinancialReport.Expenses(new BigDecimal("6000.00"), 6, 4, cats, base.expenses().items()), base.monthCharges(),
                base.delinquency(), base.balance(), true);
        byte[] pdf = new FinanceReportPdf().render(r);
        Files.write(Path.of("target/finance-report-worst-case.pdf"), pdf);
        var rd = read(pdf);
        assertThat(rd.getNumberOfPages()).isEqualTo(3);
        assertThat(text(rd, 1)).contains("Cuota extraordinaria: Portón", "Otras cuotas extraordinarias", "Seguros", "Otros",
                "2 pagos por conciliar por $3,000.00", "Saldo inicial del mes: $34,000.00", "Elaboró");
    }

    static void noInternals(String t) {
        assertThat(t).doesNotContainPattern("[0-9a-f]{24}");
        assertThat(t).doesNotContainPattern("\\b(PENDING|RECONCILED|REGULAR|EXTRAORDINARY|SERVICES|PAYROLL|MAINTENANCE|CURRENT_FEES|ARREARS|CREDIT|D1_30|D90_PLUS|OPENING|NONE)\\b");
        assertThat(t).doesNotContainPattern("\\d{4}-\\d{2}(?!\\d)");
        assertThat(t).doesNotContain("T00:00", "null", "@", "fondo", "board");
    }
}
