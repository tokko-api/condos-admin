package com.condos.board.report;

import com.condos.board.finance.FinancialReport;
import com.condos.shared.dto.FinancialMonth;
import com.lowagie.text.pdf.BaseFont;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.List;
import java.util.Locale;

/**
 * S11-06 (BE-11.6-3): PDF carta del reporte financiero, maqueta §6 de sprint-11-diseno-reporte-financiero.md, sobre el
 * marco de {@link PdfFrame} (el mismo del reporte de trabajo). Disposición FIJA para que el número de páginas siga la
 * fórmula del diseño: página 1 = resumen; página 2 = cuotas del mes, morosidad y hasta {@value #DETAIL_P2} filas del
 * detalle por unidad ({@value #ROWS_PER_PAGE} por página después); el anexo de egresos empieza siempre en página nueva
 * con {@value #ANNEX_P1} filas ({@value #ROWS_PER_PAGE} después). Topes: {@value #MAX_UNITS} unidades y
 * {@value #MAX_EXPENSES} egresos (+ una línea "y k más", que cuenta como fila). Ninguna cifra depende del color.
 * La versión para residentes no trae detalle por unidad, proveedores, archivos ni firmas (el servidor ya los quitó del
 * {@link FinancialReport}; aquí tampoco se dibujan).
 */
public final class FinanceReportPdf extends PdfFrame {

    public static final int DETAIL_P2 = 21, ANNEX_P1 = 33, ROWS_PER_PAGE = 35;
    public static final int MAX_UNITS = 200, MAX_EXPENSES = 300;

    public byte[] render(FinancialReport r) {
        return twoPass("Reporte financiero · " + safe(r.board().name()), pass -> {
            var ctx = new Ctx(pass, r);
            ctx.summaryPage();
            ctx.chargesAndDelinquency();
            ctx.annex();
            return ctx;
        });
    }

    /** Páginas esperadas según §6: 1 + páginas del detalle por unidad + páginas del anexo (mínimo 3). */
    public static int expectedPages(int delinquentUnits, int expenses, boolean residents) {
        int u = residents ? 0 : Math.min(delinquentUnits, MAX_UNITS) + (delinquentUnits > MAX_UNITS ? 1 : 0);
        int e = Math.min(expenses, MAX_EXPENSES) + (expenses > MAX_EXPENSES ? 1 : 0);
        int detail = 1 + (int) Math.ceil(Math.max(0, u - DETAIL_P2) / (double) ROWS_PER_PAGE);
        int annex = 1 + (int) Math.ceil(Math.max(0, e - ANNEX_P1) / (double) ROWS_PER_PAGE);
        return 1 + detail + annex;
    }

    /** Columna: a la izquierda en {@code x} con ancho {@code w}, o alineada a la derecha con el borde en {@code x}. */
    record Col(String label, float x, float w, boolean right) {
        static Col left(String label, float x, float w) { return new Col(label, M + x, w, false); }
        static Col right(String label, float x) { return new Col(label, M + x, 0, true); }
    }

    private final class Ctx extends Page {
        final FinancialReport r;
        final YearMonth p;
        final boolean residents;
        final String month;

        Ctx(Pass pass, FinancialReport r) {
            super(pass);
            this.r = r;
            this.p = YearMonth.parse(r.period());
            this.residents = r.forResidents();
            this.month = SpanishDates.monthYear(p);
        }

        @Override
        protected String runningHeader() {
            return safe(r.board().name()) + " · Reporte financiero · " + month;
        }

        @Override
        protected String footerText() {
            return "Generado el " + SpanishDates.dateTime(r.generatedAt()) + " por " + safe(r.generatedByName());
        }

        String cutoffLong() {
            return SpanishDates.longDate(r.cutoffDate());
        }

        /* ---------------------------------------------------------------- página 1 */

        void summaryPage() {
            text(regular, 10, MID, M, TOP - 10, "Condomina");
            textRight(regular, 10, MID, W - M, TOP - 10, "Reporte financiero");
            text(bold, 20, BLACK, M, TOP - 38, fit(bold, 20, safe(r.board().name()).toUpperCase(new Locale("es", "MX")), CONTENT_W));
            text(regular, 11, DARK, M, TOP - 56, "Periodo: " + SpanishDates.period(p.atDay(1), p.atEndOfMonth()));
            text(regular, 10, DARK, M, TOP - 70, r.inProgress()
                    ? "Cifras al " + cutoffLong() + " (mes en curso; pueden cambiar)"
                    : "Cifras al cierre del " + cutoffLong());
            text(regular, 9, MID, M, TOP - 84, residents
                    ? "Versión para residentes · Sin datos personales de ninguna unidad"
                    : "Versión para la administración y el comité · Incluye datos por unidad: no la publiques");
            line(TOP - 92);
            text(bold, 13, BLACK, M, TOP - 110, "Resumen");

            BigDecimal in = r.income().total(), out = r.expenses().total(), net = in.subtract(out);
            float bw = (CONTENT_W - 3 * 8) / 4, by = TOP - 176, bh = 56;
            var bal = r.balance();
            String[] fourth = switch (bal.mode()) {
                case "OPENING" -> new String[]{FinanceLabels.money(bal.monthClosing()), "Saldo final del mes",
                        "Inicial: " + FinanceLabels.money(bal.monthOpening())};
                case "BEFORE_OPENING" -> new String[]{"—", "Saldo final del mes",
                        "Sin datos antes del " + SpanishDates.shortDate(bal.opening().asOf())};
                default -> bal.cumulative() == null || bal.cumulative().since() == null
                        ? new String[]{"—", "Acumulado", "Sin movimientos registrados"}
                        : new String[]{FinanceLabels.money(bal.cumulative().net()),
                        "Acumulado desde " + SpanishDates.monthYearShort(YearMonth.parse(bal.cumulative().since())), "Sin saldo inicial"};
            };
            String[][] kpis = {
                    {FinanceLabels.money(in), "Ingresos cobrados", r.income().payments() == 1 ? "1 pago conciliado" : r.income().payments() + " pagos conciliados"},
                    {FinanceLabels.money(out), "Egresos", r.expenses().count() == 0 ? "Sin egresos"
                            : r.expenses().withReceipt() + " de " + r.expenses().count() + " con comprobante"},
                    {FinanceLabels.money(net), "Saldo del mes", FinanceLabels.netLabel(in, out)},
                    fourth};
            for (int i = 0; i < 4; i++) {
                float bx = M + i * (bw + 8);
                box(bx, by, bw, bh, false);
                text(bold, 14, BLACK, bx + 8, by + bh - 20, fit(bold, 14, kpis[i][0], bw - 16));
                float ls = shrink(regular, kpis[i][1], 9, bw - 16);
                text(regular, ls, DARK, bx + 8, by + bh - 34, fit(regular, ls, kpis[i][1], bw - 16));
                BaseFont f = i == 2 ? bold : regular; // "Superávit"/"Déficit" en negritas: nunca solo color
                float cs = shrink(f, kpis[i][2], 8.5f, bw - 16);
                text(f, cs, i == 2 ? BLACK : MID, bx + 8, by + bh - 47, fit(f, cs, kpis[i][2], bw - 16));
            }
            text(regular, 10, DARK, M, by - 16, fit(regular, 10, FinanceLabels.sentence(p, in, out), CONTENT_W));
            String balanceLine = switch (bal.mode()) {
                case "OPENING" -> "Saldo inicial del mes: " + FinanceLabels.money(bal.monthOpening()) + " · Ingresos: "
                        + FinanceLabels.money(in) + " · Egresos: " + FinanceLabels.money(out) + " · Saldo final del mes: "
                        + FinanceLabels.money(bal.monthClosing());
                case "BEFORE_OPENING" -> "Sin datos antes del " + SpanishDates.longDate(bal.opening().asOf())
                        + " (fecha del saldo inicial).";
                default -> "Sin saldo inicial: solo lo registrado en Condomina.";
            };
            text(regular, 9, DARK, M, by - 30, fit(regular, 9, balanceLine, CONTENT_W));
            y = by - 38; // 524

            // Ingresos por concepto (≤ 8 filas + Total).
            sectionTitle("Ingresos por concepto");
            var concepts = r.income().byConcept();
            if (concepts.isEmpty()) {
                text(regular, 10, DARK, M, y - 12, "No hubo pagos conciliados en " + month + ".");
                y -= 18;
            } else {
                Col[] t = {Col.left("Concepto", 0, 300), Col.right("Monto", 404), Col.right("% del total", 504)};
                head(t);
                int i = 0;
                for (var c : concepts.subList(0, Math.min(8, concepts.size()))) {
                    row(t, i++, false, FinanceLabels.concept(c.key(), c.concept(), p), FinanceLabels.money(c.amount()),
                            FinanceLabels.percent1(c.amount(), in));
                }
                row(t, i, true, "Total", FinanceLabels.money(in), "100.0 %");
            }
            var pend = r.income().pendingReconciliation();
            if (pend != null && pend.count() > 0) {
                text(regular, 9, DARK, M, y - 11, fit(regular, 9, FinanceLabels.pendingReconciliation(pend.count(), pend.amount()), CONTENT_W));
                y -= 14;
            }

            // Egresos por categoría (≤ 6 filas + Total) con barra proporcional al mayor.
            sectionTitle("Egresos por categoría");
            var cats = r.expenses().byCategory();
            if (cats.isEmpty()) {
                text(regular, 10, DARK, M, y - 12, "No se registraron egresos en " + month + ".");
                y -= 18;
            } else {
                Col[] t = {Col.left("Categoría", 0, 124), Col.right("Monto", 370), Col.right("%", 440), Col.right("Egresos", 504)};
                head(t);
                BigDecimal max = cats.stream().map(FinancialMonth.Category::amount).max(BigDecimal::compareTo).orElse(BigDecimal.ONE);
                int i = 0;
                for (var c : cats.subList(0, Math.min(6, cats.size()))) {
                    float top = y;
                    row(t, i++, false, FinanceLabels.category(c.category()), FinanceLabels.money(c.amount()),
                            FinanceLabels.percent1(c.amount(), out), String.valueOf(c.count()));
                    bar(M + 128, top - 13, 120, max.signum() == 0 ? 0 : c.amount().floatValue() / max.floatValue());
                }
                row(t, i, true, "Total", FinanceLabels.money(out), "100.0 %", String.valueOf(r.expenses().count()));
            }

            if (!residents) signatures();
        }

        /** Pista de 120×8 pt #EEE con relleno #666 proporcional; el monto y el % van escritos en la fila. */
        void bar(float x, float by, float w, float ratio) {
            cb.setColorFill(FILL);
            cb.rectangle(x, by, w, 8);
            cb.fill();
            cb.setLineWidth(0.5f);
            cb.setColorStroke(BORDER);
            cb.rectangle(x, by, w, 8);
            cb.stroke();
            float fw = Math.max(0, Math.min(1, ratio)) * w;
            if (fw > 0) {
                cb.setColorFill(MID);
                cb.rectangle(x, by, fw, 8);
                cb.fill();
            }
        }

        /** Firmas (solo administración), al pie de la página 1 (debajo de lo más bajo que puede llegar el contenido). */
        void signatures() {
            float x2 = M + 262;
            text(bold, 9, BLACK, M, 132, "Elaboró");
            text(bold, 9, BLACK, x2, 132, "Revisó");
            cb.setColorStroke(BLACK);
            cb.setLineWidth(0.75f);
            cb.moveTo(M, 104);
            cb.lineTo(M + 220, 104);
            cb.moveTo(x2, 104);
            cb.lineTo(x2 + 220, 104);
            cb.stroke();
            text(regular, 9, DARK, M, 93, fit(regular, 9, safe(r.generatedByName()), 220));
            text(regular, 8.5f, MID, M, 82, "Administración");
            text(regular, 9, DARK, x2, 93, "Nombre y firma");
            text(regular, 8.5f, MID, x2, 82, "Comité de vigilancia");
        }

        /* ---------------------------------------------------------------- página 2 */

        void chargesAndDelinquency() {
            newPage();
            sectionTitle("Cuotas del mes: generadas y cobradas");
            var mc = r.monthCharges();
            int n = mc.regular().count() + mc.extraordinary().count();
            float tableTop = y;
            if (n == 0) {
                text(regular, 10, DARK, M, y - 12, "No se generaron cuotas en " + month + ".");
            } else {
                Col[] t = {Col.left("Tipo", 0, 130), Col.right("Generado", 215), Col.right("Cobrado al " + SpanishDates.shortDate(r.cutoffDate()), 330),
                        Col.right("Pendiente", 410), Col.left("Cobranza", 418, 86)};
                head(t);
                int i = 0;
                if (mc.regular().count() > 0) row(t, i++, false, chargeRow("Cuotas de mantenimiento", mc.regular()));
                if (mc.extraordinary().count() > 0) row(t, i++, false, chargeRow("Cuotas extraordinarias", mc.extraordinary()));
                var total = new FinancialMonth.ChargeTotals(n, mc.regular().billed().add(mc.extraordinary().billed()),
                        mc.regular().collected().add(mc.extraordinary().collected()));
                row(t, i, true, chargeRow("Total", total));
            }
            y = tableTop - ROW * 4; // encabezado + 3 filas fijas: la disposición no depende de cuántas hay
            text(regular, 9, MID, M, y - 11, "Cuenta lo pagado de las cuotas de " + month + " hasta el " + cutoffLong() + ".");
            y -= 14;

            var d = r.delinquency();
            sectionTitle("Morosidad al " + cutoffLong());
            text(regular, 10, BLACK, M, y - 11, d.units() == 0
                    ? "Ninguna unidad tiene adeudo vencido · Monto vencido: " + FinanceLabels.money(d.amount())
                    : "Unidades con adeudo vencido: " + FinanceLabels.delinquentUnits(d.units(), r.unitsActive())
                    + " · Monto vencido: " + FinanceLabels.money(d.amount()));
            y -= 14;
            Col[] at = {Col.left("Antigüedad", 0, 300), Col.right("Cargos", 404), Col.right("Monto", 504)};
            head(at);
            for (int i = 0; i < 4; i++) {
                var a = i < d.aging().size() ? d.aging().get(i) : null;
                if (a == null) row(at, i, false, "", "", "");
                else row(at, i, false, FinanceLabels.aging(a.key()), String.valueOf(a.charges()), FinanceLabels.money(a.amount()));
            }

            sectionTitle("Detalle por unidad");
            if (residents) {
                text(regular, 10, DARK, M, y - 12, "El detalle por unidad lo revisa el comité con la administración.");
                y -= 18;
                return;
            }
            var units = d.byUnit() == null ? List.<FinancialReport.UnitRow>of() : d.byUnit();
            if (units.isEmpty()) {
                text(regular, 10, DARK, M, y - 12, "Ninguna unidad tiene adeudo vencido al " + cutoffLong() + ".");
                y -= 18;
                return;
            }
            Col[] t = {Col.left("Unidad", 0, 116), Col.left("Propietario", 120, 176), Col.right("Cargos", 340),
                    Col.left("Vencido desde", 350, 80), Col.right("Monto", 504)};
            head(t);
            int shown = Math.min(units.size(), MAX_UNITS);
            for (int i = 0; i < shown; i++) {
                if (y - ROW < BOTTOM) { newPage(); head(t); }
                var u = units.get(i);
                row(t, i, false, safe(u.identifier()), u.ownerName() == null ? "Sin propietario" : safe(u.ownerName()),
                        String.valueOf(u.charges()), u.oldestDueDate() == null ? "—" : SpanishDates.shortDate(u.oldestDueDate()),
                        FinanceLabels.money(u.amount()));
            }
            if (units.size() > shown) {
                if (y - ROW < BOTTOM) { newPage(); head(t); }
                text(regular, 9, DARK, M + 4, y - 13, FinanceLabels.moreUnits(units.size() - shown));
                y -= ROW;
            }
        }

        String[] chargeRow(String label, FinancialMonth.ChargeTotals t) {
            String pct = FinanceLabels.percent1(t.collected(), t.billed());
            String level = FinanceLabels.collectionLevel(t.collected(), t.billed());
            return new String[]{label, FinanceLabels.money(t.billed()), FinanceLabels.money(t.collected()),
                    FinanceLabels.money(t.billed().subtract(t.collected())), level.isEmpty() ? pct : pct + " " + level};
        }

        /* ---------------------------------------------------------------- anexo */

        void annex() {
            newPage();
            sectionTitle("Anexo. Egresos del mes y comprobantes");
            text(regular, 9, MID, M, y - 11, residents
                    ? "Comprobante: Sí o No. La administración resguarda los archivos."
                    : "Los comprobantes se listan aquí y se consultan en Condomina, en Egresos del condominio.");
            y -= 14;
            var items = r.expenses().items() == null ? List.<FinancialReport.ExpenseItem>of() : r.expenses().items();
            if (items.isEmpty()) {
                text(regular, 10, DARK, M, y - 12, "No se registraron egresos en " + month + ".");
                y -= 18;
                return;
            }
            Col[] t = residents
                    ? new Col[]{Col.left("Fecha", 0, 66), Col.left("Concepto", 70, 216), Col.left("Categoría", 290, 76),
                    Col.right("Monto", 420), Col.left("Comprobante", 424, 80)}
                    : new Col[]{Col.left("Fecha", 0, 58), Col.left("Concepto", 62, 126), Col.left("Categoría", 190, 72),
                    Col.left("Proveedor", 264, 76), Col.right("Monto", 400), Col.left("Comprobante", 404, 100)};
            head(t);
            int shown = Math.min(items.size(), MAX_EXPENSES);
            for (int i = 0; i < shown; i++) {
                if (y - ROW < BOTTOM) { newPage(); head(t); }
                var e = items.get(i);
                String date = e.expenseDate() == null ? "—" : SpanishDates.shortDate(e.expenseDate());
                String receipt = !e.hasReceipt() ? "No" : residents || e.receiptFileName() == null ? "Sí" : "Sí: " + safe(e.receiptFileName());
                if (residents) {
                    row(t, i, false, date, safe(e.concept()), FinanceLabels.category(e.category()), FinanceLabels.money(e.amount()), receipt);
                } else {
                    row(t, i, false, date, safe(e.concept()), FinanceLabels.category(e.category()),
                            e.providerName() == null ? "—" : safe(e.providerName()), FinanceLabels.money(e.amount()), receipt);
                }
            }
            if (items.size() > shown) {
                if (y - ROW < BOTTOM) { newPage(); head(t); }
                text(regular, 9, DARK, M + 4, y - 13, FinanceLabels.moreExpenses(items.size() - shown));
                y -= ROW;
            }
        }

        /* ---------------------------------------------------------------- primitivas */

        /** Tamaño (de {@code size} a 7.5 pt) con el que {@code s} cabe en {@code max}; si ni así cabe, {@code fit} recorta. */
        float shrink(BaseFont f, String s, float size, float max) {
            float z = size;
            while (z > 7.5f && f.getWidthPoint(s, z) > max) z -= 0.5f;
            return z;
        }

        /** Título de sección compacto (12 pt, 20 pt de alto): la disposición fija de §6 cuenta con él. */
        void sectionTitle(String t) {
            text(bold, 12, BLACK, M, y - 14, fit(bold, 12, t, CONTENT_W));
            y -= 20;
        }

        /** Encabezado de tabla (negritas 9 pt) con la alineación de cada columna y regla inferior. */
        void head(Col[] cols) {
            for (Col c : cols) {
                if (c.right()) textRight(bold, 9, BLACK, c.x() - 4, y - 13, c.label());
                else text(bold, 9, BLACK, c.x() + 4, y - 13, fit(bold, 9, c.label(), c.w() - 4));
            }
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.75f);
            cb.moveTo(M, y - ROW);
            cb.lineTo(W - M, y - ROW);
            cb.stroke();
            y -= ROW;
        }

        /** Fila de 18 pt con cebra #EEE; {@code strong} = fila de total (negritas, regla superior, sin cebra). */
        void row(Col[] cols, int i, boolean strong, String... cells) {
            if (i % 2 == 0 && !strong) {
                cb.setColorFill(FILL);
                cb.rectangle(M, y - ROW, CONTENT_W, ROW);
                cb.fill();
            }
            if (strong) line(y);
            BaseFont f = strong ? bold : regular;
            for (int c = 0; c < cols.length && c < cells.length; c++) {
                String s = cells[c] == null ? "" : cells[c];
                if (cols[c].right()) textRight(f, 9, BLACK, cols[c].x() - 4, y - 13, s);
                else text(f, 9, BLACK, cols[c].x() + 4, y - 13, fit(f, 9, s, cols[c].w() - 4));
            }
            y -= ROW;
        }
    }
}
