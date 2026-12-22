package com.condos.board.report;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S8-03 criterio 8 (§D8.2): carta 612×792, slots fijos (2 en la pág. 1, 3 en las siguientes), "Pendientes" en la
 * misma página solo si cabe, textos en español sin enums, ids, ISO, "null" ni correos; 61 tareas → truncated y
 * "Otras tareas terminadas".
 */
class WorkReportPdfTest {

    static final Instant GEN = Instant.parse("2026-12-18T16:42:00Z"); // 18 dic 2026 10:42 CDMX
    static final LocalDate FROM = LocalDate.parse("2026-12-01"), TO = LocalDate.parse("2026-12-31");

    static WorkReport report(int done, int pending) {
        List<WorkReport.DoneTask> d = new ArrayList<>();
        for (int i = 0; i < done; i++) {
            d.add(new WorkReport.DoneTask("aaaaaaaaaaaaaaaaaaaaaa" + String.format("%02d", i), "Tarea número " + (i + 1) + " — cisterna",
                    "Se cambió la válvula y se revisó la presión del agua en la torre A con el proveedor del condominio.",
                    i % 2 == 0 ? "Luis Pérez" : null, Instant.parse("2026-12-02T15:00:00Z"), Instant.parse("2026-12-06T15:00:00Z"),
                    4.0, List.of(new WorkReport.Photo("p" + i, "k-before-" + i, "image/jpeg")), List.of(), i % 3));
        }
        List<WorkReport.PendingTask> p = new ArrayList<>();
        for (int i = 0; i < pending; i++) {
            p.add(new WorkReport.PendingTask("t" + i, "Reparar bomba " + i, i == 0 ? "IN_PROGRESS" : "OPEN", null,
                    LocalDate.parse("2026-12-12"), i == 0, i == 0 ? 6 : 0));
        }
        return new WorkReport(new WorkReport.BoardRef("b", "Torres del Sol"), FROM, TO, GEN, "Ana Ruiz",
                new WorkReport.Summary(done, 1, pending, pending > 0 ? 1 : 0, done > 0 ? 3.2 : null, 0), d, p, done > 60);
    }

    static PdfReader read(byte[] pdf) throws Exception { return new PdfReader(pdf); }

    static String text(PdfReader r, int page) throws Exception { return new PdfTextExtractor(r).getTextFromPage(page); }

    static int pageOf(PdfReader r, String needle) throws Exception {
        for (int i = 1; i <= r.getNumberOfPages(); i++) if (text(r, i).contains(needle)) return i;
        return -1;
    }

    @ParameterizedTest(name = "N={0} con pendientes={1}")
    @CsvSource({"0,3", "1,3", "2,3", "3,3", "5,3", "8,3", "0,0", "2,0", "5,0"})
    void slotsFormula(int n, int pending) throws Exception {
        var r = read(new WorkReportPdf().render(report(n, pending), k -> null));
        assertThat(r.getPageSize(1).getWidth()).isEqualTo(612f);
        assertThat(r.getPageSize(1).getHeight()).isEqualTo(792f);
        int expectedLast = n == 0 ? 1 : 1 + (int) Math.ceil(Math.max(0, n - 2) / 3.0);
        if (n > 0) assertThat(pageOf(r, "Tarea número " + n + " ")).isEqualTo(expectedLast);
        int pendPage = pageOf(r, "Pendientes al 18 de diciembre de 2026");
        assertThat(pendPage).isIn(expectedLast, expectedLast + 1);
        assertThat(r.getNumberOfPages()).isEqualTo(pendPage);
        // con N = 2 en la página 1 los pendientes no caben (≥ 96 pt); con 0 o 1 sí
        if (n <= 1) assertThat(pendPage).isEqualTo(1);
        if (n == 2 && pending > 0) assertThat(pendPage).isEqualTo(2);
    }

    @Test
    void textsInSpanishWithoutInternals() throws Exception {
        var r = read(new WorkReportPdf().render(report(3, 2), k -> null));
        StringBuilder all = new StringBuilder();
        for (int i = 1; i <= r.getNumberOfPages(); i++) all.append(text(r, i)).append('\n');
        String t = all.toString();
        assertThat(t).contains("Reporte de trabajo", "TORRES DEL SOL", "Periodo: 1 al 31 de diciembre de 2026",
                "Generado el 18 dic 2026, 10:42 por Ana Ruiz", "Página 1 de " + r.getNumberOfPages(), "Terminadas", "En curso",
                "Pendientes", "Promedio de cierre", "3.2 días", "Se terminaron 3 tareas; 0 con fotos del antes y del después.",
                "Terminada el 6 dic 2026 · Luis Pérez · 4 días", "Sin asignar", "Vencida (hace 6 días)", "Sin foto",
                "Foto disponible en Condomina", "12 dic 2026");
        assertThat(t).doesNotContainPattern("\\b(OPEN|IN_PROGRESS|DONE|CANCELED|ARCHIVED)\\b");
        assertThat(t).doesNotContainPattern("\\b[0-9a-f]{24}\\b");
        assertThat(t).doesNotContain("T00:00", "null", "@").doesNotContainPattern("\\d{4}-\\d{2}-\\d{2}");
        assertThat(t).doesNotContainPattern("\\dZ\\b");
        assertThat(t).containsPattern("(enero|febrero|marzo|abril|mayo|junio|julio|agosto|septiembre|octubre|noviembre|diciembre)");
    }

    @Test
    void emptyPeriodAndNoPending() throws Exception {
        var r = read(new WorkReportPdf().render(report(0, 0), k -> null));
        String t = text(r, 1);
        assertThat(t).contains("No se terminaron tareas en este periodo.", "No hay tareas pendientes al 18 de diciembre de 2026.");
        assertThat(r.getNumberOfPages()).isEqualTo(1);
    }

    @Test
    void moreThan60TasksGoToTheOtherTable() throws Exception {
        var rep = report(61, 1);
        assertThat(rep.truncated()).isTrue();
        var r = read(new WorkReportPdf().render(rep, k -> null));
        int other = pageOf(r, "Otras tareas terminadas");
        assertThat(other).isPositive();
        assertThat(pageOf(r, "Tarea número 61 ")).isGreaterThanOrEqualTo(other);
        assertThat(pageOf(r, "Tarea número 60 ")).isEqualTo(1 + (int) Math.ceil(58 / 3.0));
    }

    @Test
    void fileNameAndPeriodLabels() {
        assertThat(WorkReportService.fileName("Torres del Sol", FROM, TO)).isEqualTo("reporte-trabajo-torres-del-sol-2026-12.pdf");
        assertThat(WorkReportService.fileName("Árboles & Peñas", LocalDate.parse("2026-11-28"), LocalDate.parse("2026-12-05")))
                .isEqualTo("reporte-trabajo-arboles-penas-2026-11-28_2026-12-05.pdf");
        assertThat(SpanishDates.period(LocalDate.parse("2026-11-28"), LocalDate.parse("2026-12-05")))
                .isEqualTo("28 de noviembre al 5 de diciembre de 2026");
        assertThat(SpanishDates.period(FROM, FROM)).isEqualTo("1 de diciembre de 2026");
        assertThat(SpanishDates.periodShort(FROM, TO)).isEqualTo("diciembre 2026");
    }

    // ===================== S9-02 (ARQ-54 / ARQ-58) =====================

    static WorkReport withBothPhotos(int done) {
        List<WorkReport.DoneTask> d = new ArrayList<>();
        for (int i = 0; i < done; i++) {
            d.add(new WorkReport.DoneTask("t" + i, "Tarea número " + (i + 1) + " — jardín", null, "Luis Pérez",
                    Instant.parse("2026-12-02T15:00:00Z"), Instant.parse("2026-12-06T15:00:00Z"), 4.0,
                    List.of(new WorkReport.Photo("b" + i, "k-before-" + i, "image/jpeg")),
                    List.of(new WorkReport.Photo("a" + i, "k-after-" + i, "image/jpeg")), 0));
        }
        return new WorkReport(new WorkReport.BoardRef("b", "Torres del Sol"), FROM, TO, GEN, "Ana Ruiz",
                new WorkReport.Summary(done, 0, 0, 0, 4.0, done), d, List.of(), done > 60);
    }

    @Test
    void pdfListsAtMost200DoneTasksAndCountsTheRest() throws Exception {
        var r = read(new WorkReportPdf().render(withBothPhotos(230), k -> null));
        StringBuilder all = new StringBuilder();
        for (int i = 1; i <= r.getNumberOfPages(); i++) all.append(text(r, i)).append('\n');
        assertThat(all.toString()).contains("Tarea número 200 ", "y 30 tareas terminadas más; consúltalas en Condomina.")
                .doesNotContain("Tarea número 201 ");
        // 60 con foto (2 + 3 por página = 21 págs.) + 140 filas: el PDF queda acotado
        assertThat(r.getNumberOfPages()).isLessThan(30);
    }

    @Test
    void pdfReadsAtMost120Photos() {
        var keys = new java.util.HashSet<String>();
        new WorkReportPdf().render(withBothPhotos(200), k -> { keys.add(k); return null; });
        assertThat(keys).hasSizeLessThanOrEqualTo(WorkReportService.MAX_PDF_PHOTOS);
    }

    @Test
    void pendingKpiFooterCountsOnlyTheOpenOnes() throws Exception {
        // report(n, 3): la 0 está EN CURSO y vencida; la 1 y la 2 están sin iniciar y a tiempo
        var t = text(read(new WorkReportPdf().render(report(0, 3), k -> null)), 1);
        assertThat(t).contains("Ninguna vencida").doesNotContain("1 vencida");
        var p = new ArrayList<>(report(0, 3).pending());
        p.set(1, new WorkReport.PendingTask("t1", "Reparar bomba 1", "OPEN", null, LocalDate.parse("2026-12-10"), true, 8));
        var base = report(0, 3);
        var rep = new WorkReport(base.board(), FROM, TO, GEN, "Ana Ruiz", base.summary(), base.done(), p, false);
        assertThat(text(read(new WorkReportPdf().render(rep, k -> null)), 1)).contains("1 vencida");
        assertThat(WorkReportPdf.overdueNote(2)).isEqualTo("2 vencidas");
    }
}
