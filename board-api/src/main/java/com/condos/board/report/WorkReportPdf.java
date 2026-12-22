package com.condos.board.report;

import com.lowagie.text.Document;
import com.lowagie.text.Image;
import com.lowagie.text.PageSize;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfWriter;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * S8-03 (BE-8.6): PDF carta vertical según la maqueta §D8.2. Coordenadas absolutas (determinísticas): página 1 con
 * encabezado + resumen + 2 tareas; las siguientes con encabezado corto + 3 tareas; cada tarea en un slot fijo de
 * {@value #SLOT} pt que no se parte entre páginas. Solo negro y grises: se entiende impreso en blanco y negro.
 * Se dibuja dos veces: la primera solo cuenta páginas para el pie "Página i de n".
 */
public final class WorkReportPdf {

    public static final float W = 612, H = 792, M = 54;
    public static final float SLOT = 207;
    static final float TOP = H - M;            // 738
    static final float BOTTOM = M + 12;        // 66: por encima del pie
    static final float CONTENT_W = W - 2 * M;  // 504
    static final float PHOTO_W = 230, PHOTO_H = 130;
    static final float ROW = 18;

    static final Color BLACK = new Color(0x00, 0x00, 0x00);
    static final Color DARK = new Color(0x33, 0x33, 0x33);
    static final Color MID = new Color(0x66, 0x66, 0x66);
    static final Color BORDER = new Color(0x99, 0x99, 0x99);
    static final Color FILL = new Color(0xEE, 0xEE, 0xEE);

    private final BaseFont regular;
    private final BaseFont bold;

    public WorkReportPdf() {
        try {
            regular = BaseFont.createFont(BaseFont.HELVETICA, BaseFont.CP1252, BaseFont.NOT_EMBEDDED);
            bold = BaseFont.createFont(BaseFont.HELVETICA_BOLD, BaseFont.CP1252, BaseFont.NOT_EMBEDDED);
        } catch (Exception ex) {
            throw new IllegalStateException("No se pudieron cargar las fuentes del PDF", ex);
        }
    }

    /**
     * @param photo key → JPEG ya reducido (o null si no se pudo leer). Se llama solo para las primeras 60 tareas y,
     *              S9-02 (ARQ-54), como máximo {@link WorkReportService#MAX_PDF_PHOTOS} veces por PDF.
     */
    public byte[] render(WorkReport r, Function<String, byte[]> photo) {
        var cache = new java.util.HashMap<String, byte[]>();
        Function<String, byte[]> cached = k -> cache.computeIfAbsent(k, kk -> {
            if (cache.size() >= WorkReportService.MAX_PDF_PHOTOS) return new byte[0]; // "Foto disponible en Condomina"
            byte[] b = photo.apply(kk);
            return b == null ? new byte[0] : b;
        });
        int pages = draw(r, cached, OutputStream.nullOutputStream(), 0);
        var out = new ByteArrayOutputStream();
        draw(r, cached, out, pages);
        return out.toByteArray();
    }

    /** Dibuja el documento; devuelve el número de páginas. */
    private int draw(WorkReport r, Function<String, byte[]> photo, OutputStream os, int total) {
        Document doc = new Document(PageSize.LETTER, M, M, M, M);
        try {
            PdfWriter writer = PdfWriter.getInstance(doc, os);
            doc.addTitle("Reporte de trabajo · " + safe(r.board().name()));
            doc.addCreator("Condomina");
            doc.open();
            var ctx = new Ctx(writer.getDirectContent(), doc, r, total);
            ctx.firstPage();
            int shown = Math.min(r.done().size(), WorkReportService.MAX_PHOTO_TASKS);
            if (r.done().isEmpty()) {
                ctx.text(regular, 11, DARK, M, ctx.y - 14, "No se terminaron tareas en este periodo.");
                ctx.y -= 26;
            }
            for (int i = 0; i < shown; i++) {
                if (ctx.y - SLOT < BOTTOM) ctx.newPage();
                ctx.slot(r.done().get(i), photo);
            }
            // S9-02 (ARQ-54): a lo más MAX_PDF_DONE terminadas en el PDF; el resto se cuenta al final de la lista.
            int listed = Math.min(r.done().size(), WorkReportService.MAX_PDF_DONE);
            if (listed > shown) ctx.otherDone(r.done().subList(shown, listed), r.done().size() - listed);
            ctx.pending();
            ctx.footer();
            int n = writer.getPageNumber();
            doc.close();
            return n;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("No se pudo generar el PDF", ex);
        }
    }

    /** Estado de dibujo de una pasada. */
    private final class Ctx {
        final PdfContentByte cb;
        final Document doc;
        final WorkReport r;
        final int total;
        int page = 1;
        float y;

        Ctx(PdfContentByte cb, Document doc, WorkReport r, int total) {
            this.cb = cb;
            this.doc = doc;
            this.r = r;
            this.total = total;
        }

        void firstPage() {
            text(regular, 10, MID, M, TOP - 10, "Condomina");
            textRight(regular, 10, MID, W - M, TOP - 10, "Reporte de trabajo");
            text(bold, 20, BLACK, M, TOP - 38, fit(bold, 20, safe(r.board().name()).toUpperCase(new Locale("es", "MX")), CONTENT_W));
            text(regular, 11, DARK, M, TOP - 56, "Periodo: " + SpanishDates.period(r.from(), r.to()));
            line(TOP - 66);
            text(bold, 13, BLACK, M, TOP - 86, "Resumen");
            var s = r.summary();
            float bw = (CONTENT_W - 3 * 8) / 4, by = TOP - 152, bh = 56;
            String[][] kpis = {
                    {String.valueOf(s.done()), "Terminadas", ""},
                    {String.valueOf(s.inProgress()), "En curso", ""},
                    {String.valueOf(s.open()), "Pendientes", overdueNote(openOverdue(r))},
                    {avg(s.avgCloseDays()), "Promedio de cierre", "De creada a terminada"}};
            for (int i = 0; i < 4; i++) {
                float bx = M + i * (bw + 8);
                box(bx, by, bw, bh, false);
                text(bold, 16, BLACK, bx + 8, by + bh - 22, kpis[i][0]);
                text(regular, 9, DARK, bx + 8, by + bh - 36, kpis[i][1]);
                if (!kpis[i][2].isEmpty()) text(regular, 8.5f, MID, bx + 8, by + bh - 48, kpis[i][2]);
            }
            String sentence = (s.done() == 1 ? "Se terminó 1 tarea; " : "Se terminaron " + s.done() + " tareas; ")
                    + s.doneWithBeforeAfter() + " con fotos del antes y del después.";
            text(regular, 10, DARK, M, by - 18, sentence);
            text(bold, 13, BLACK, M, by - 42, "Trabajo realizado");
            y = by - 50; // 2 slots de 207 caben hasta el pie
        }

        void newPage() {
            footer();
            doc.newPage();
            page++;
            String head = safe(r.board().name()) + " · Reporte de trabajo · " + SpanishDates.periodShort(r.from(), r.to());
            text(regular, 9, MID, M, TOP - 9, fit(regular, 9, head, CONTENT_W));
            line(TOP - 16);
            y = TOP - 24;
        }

        void footer() {
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.5f);
            cb.moveTo(M, M);
            cb.lineTo(W - M, M);
            cb.stroke();
            text(regular, 9, MID, M, M - 14, fit(regular, 9, "Generado el " + SpanishDates.dateTime(r.generatedAt()) + " por "
                    + safe(r.generatedByName()), CONTENT_W - 90));
            textRight(regular, 9, MID, W - M, M - 14, "Página " + page + " de " + Math.max(total, page));
        }

        /** Tarea terminada en su slot fijo de 207 pt. */
        void slot(WorkReport.DoneTask t, Function<String, byte[]> photo) {
            float top = y;
            text(bold, 12, BLACK, M, top - 14, fit(bold, 12, safe(t.title()), CONTENT_W));
            String meta = "Terminada el " + (t.completedAt() != null ? SpanishDates.shortDate(t.completedAt()) : "—") + " · "
                    + (t.assigneeName() != null ? t.assigneeName() : "Sin asignar") + " · " + days(t.closeDays());
            text(regular, 9, DARK, M, top - 28, fit(regular, 9, meta, CONTENT_W));
            List<String> desc = wrap(regular, 9, safe(t.description()), CONTENT_W, 2);
            for (int i = 0; i < desc.size(); i++) text(regular, 9, MID, M, top - 41 - i * 11, desc.get(i));
            float py = top - 60 - PHOTO_H;
            photoBox(M, py, t.before().isEmpty() ? null : t.before().get(0).key(), photo);
            photoBox(M + CONTENT_W - PHOTO_W, py, t.after().isEmpty() ? null : t.after().get(0).key(), photo);
            text(bold, 9, BLACK, M, py - 12, "Antes");
            text(bold, 9, BLACK, M + CONTENT_W - PHOTO_W, py - 12, "Después");
            if (t.extraPhotos() > 0) {
                textRight(regular, 8.5f, MID, W - M, py - 12, "+" + t.extraPhotos() + (t.extraPhotos() == 1 ? " foto" : " fotos") + " en la tarea");
            }
            y = top - SLOT;
        }

        void photoBox(float x, float by, String key, Function<String, byte[]> photo) {
            box(x, by, PHOTO_W, PHOTO_H, true);
            if (key == null) {
                textCenter(regular, 10, MID, x + PHOTO_W / 2, by + PHOTO_H / 2 - 4, "Sin foto");
                return;
            }
            byte[] jpg = photo.apply(key);
            if (jpg == null || jpg.length == 0) {
                textCenter(regular, 9, MID, x + PHOTO_W / 2, by + PHOTO_H / 2 - 4, "Foto disponible en Condomina");
                return;
            }
            try {
                Image img = Image.getInstance(jpg);
                float s = Math.min((PHOTO_W - 2) / img.getWidth(), (PHOTO_H - 2) / img.getHeight()); // contain
                float iw = img.getWidth() * s, ih = img.getHeight() * s;
                img.scaleAbsolute(iw, ih);
                img.setAbsolutePosition(x + (PHOTO_W - iw) / 2, by + (PHOTO_H - ih) / 2);
                cb.addImage(img);
            } catch (Exception ex) {
                org.slf4j.LoggerFactory.getLogger(WorkReportPdf.class).error("Unhandled exception", ex);
                textCenter(regular, 9, MID, x + PHOTO_W / 2, by + PHOTO_H / 2 - 4, "Foto disponible en Condomina");
            }
        }

        /** Tareas terminadas más allá de las 60 con foto: tabla Tarea · Terminada · Responsable. */
        void otherDone(List<WorkReport.DoneTask> rest, int omitted) {
            float[] cols = {M, M + 300, M + 390};
            title("Otras tareas terminadas", rest.isEmpty());
            header(cols, new String[]{"Tarea", "Terminada", "Responsable"});
            int i = 0;
            for (var t : rest) {
                if (y - ROW < BOTTOM) { newPage(); header(cols, new String[]{"Tarea", "Terminada", "Responsable"}); }
                row(cols, new float[]{290, 85, 114}, i++, safe(t.title()),
                        t.completedAt() != null ? SpanishDates.shortDate(t.completedAt()) : "—",
                        t.assigneeName() != null ? t.assigneeName() : "Sin asignar");
            }
            if (omitted > 0) {
                if (y - ROW < BOTTOM) newPage();
                text(regular, 9, DARK, M, y - 13, "y " + omitted + (omitted == 1 ? " tarea terminada más" : " tareas terminadas más")
                        + "; consúltalas en Condomina.");
                y -= ROW;
            }
            y -= 10;
        }

        void pending() {
            var list = r.pending();
            String at = SpanishDates.longDate(java.time.LocalDate.ofInstant(r.generatedAt(), SpanishDates.CDMX));
            title("Pendientes al " + at, list.isEmpty());
            if (list.isEmpty()) {
                text(regular, 10, DARK, M, y - 12, "No hay tareas pendientes al " + at + ".");
                y -= 20;
                return;
            }
            float[] cols = {M, M + 210, M + 330, M + 410};
            String[] head = {"Tarea", "Responsable", "Fecha límite", "Estado"};
            header(cols, head);
            int max = Math.min(list.size(), 40);
            for (int i = 0; i < max; i++) {
                if (y - ROW < BOTTOM) { newPage(); header(cols, head); }
                var p = list.get(i);
                row(cols, new float[]{204, 114, 74, 94}, i, safe(p.title()),
                        p.assigneeName() != null ? p.assigneeName() : "Sin asignar",
                        p.dueDate() != null ? SpanishDates.shortDate(p.dueDate()) : "Sin fecha", statusText(p));
            }
            if (list.size() > max) {
                if (y - ROW < BOTTOM) newPage();
                int k = list.size() - max;
                text(regular, 9, DARK, M, y - 13, "y " + k + (k == 1 ? " pendiente más" : " pendientes más") + "; consúltalos en Condomina.");
                y -= ROW;
            }
        }

        /** Título de sección: en la misma página si caben título + encabezado + 3 filas (o título + frase si vacía). */
        void title(String t, boolean empty) {
            float need = empty ? 40 : 96;
            if (y - need < BOTTOM) newPage();
            text(bold, 13, BLACK, M, y - 18, t);
            y -= 26;
        }

        void header(float[] cols, String[] labels) {
            for (int i = 0; i < cols.length; i++) text(bold, 9, BLACK, cols[i] + 4, y - 13, labels[i]);
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.75f);
            cb.moveTo(M, y - ROW);
            cb.lineTo(W - M, y - ROW);
            cb.stroke();
            y -= ROW;
        }

        void row(float[] cols, float[] widths, int i, String... cells) {
            if (i % 2 == 0) {
                cb.setColorFill(FILL);
                cb.rectangle(M, y - ROW, CONTENT_W, ROW);
                cb.fill();
            }
            for (int c = 0; c < cells.length; c++) text(regular, 9, BLACK, cols[c] + 4, y - 13, fit(regular, 9, cells[c], widths[c] - 4));
            y -= ROW;
        }

        void box(float x, float by, float w, float h, boolean filled) {
            cb.setLineWidth(0.75f);
            cb.setColorStroke(BORDER);
            if (filled) {
                cb.setColorFill(FILL);
                cb.rectangle(x, by, w, h);
                cb.fillStroke();
            } else {
                cb.rectangle(x, by, w, h);
                cb.stroke();
            }
        }

        void line(float ly) {
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.75f);
            cb.moveTo(M, ly);
            cb.lineTo(W - M, ly);
            cb.stroke();
        }

        void text(BaseFont f, float size, Color c, float x, float ty, String s) { show(f, size, c, x, ty, s, PdfContentByte.ALIGN_LEFT); }
        void textRight(BaseFont f, float size, Color c, float x, float ty, String s) { show(f, size, c, x, ty, s, PdfContentByte.ALIGN_RIGHT); }
        void textCenter(BaseFont f, float size, Color c, float x, float ty, String s) { show(f, size, c, x, ty, s, PdfContentByte.ALIGN_CENTER); }

        void show(BaseFont f, float size, Color c, float x, float ty, String s, int align) {
            cb.beginText();
            cb.setFontAndSize(f, size);
            cb.setColorFill(c);
            cb.showTextAligned(align, s, x, ty, 0);
            cb.endText();
        }
    }

    /**
     * S9-02 (ARQ-58 / S8-REV-05): el KPI "Pendientes" cuenta las OPEN; su pie cuenta las vencidas de ESAS mismas
     * (las en curso vencidas se ven en la tabla "Pendientes al…" con su estado).
     */
    static int openOverdue(WorkReport r) {
        return (int) r.pending().stream().filter(p -> p.overdue() && "OPEN".equals(p.status())).count();
    }

    static String overdueNote(int k) {
        return k == 0 ? "Ninguna vencida" : k + (k == 1 ? " vencida" : " vencidas");
    }

    static String statusText(WorkReport.PendingTask p) {
        if (p.overdue()) return p.daysOverdue() <= 1 ? "Vencida (hace 1 día)" : "Vencida (hace " + p.daysOverdue() + " días)";
        return "IN_PROGRESS".equals(p.status()) ? "En curso" : "Pendiente";
    }

    static String avg(Double d) {
        if (d == null) return "—";
        if (d < 1) return "Menos de 1 día";
        return String.format(Locale.ROOT, "%.1f días", d);
    }

    static String days(Double d) {
        if (d == null) return "—";
        if (d < 1) return "menos de 1 día";
        long n = Math.round(d);
        return n == 1 ? "1 día" : n + " días";
    }

    /** Texto plano seguro para WinAnsi: sin controles; los caracteres fuera de CP1252 se reemplazan. */
    static String safe(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        java.nio.charset.CharsetEncoder enc = java.nio.charset.Charset.forName("windows-1252").newEncoder();
        s.codePoints().forEach(cp -> {
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) { sb.append(' '); return; }
            String ch = new String(Character.toChars(cp));
            sb.append(enc.canEncode(ch) ? ch : "?");
        });
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    /** Recorta a una línea con "…" si no cabe. */
    String fit(BaseFont f, float size, String s, float max) {
        if (f.getWidthPoint(s, size) <= max) return s;
        String e = "…";
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (f.getWidthPoint(s.substring(0, mid).trim() + e, size) <= max) lo = mid; else hi = mid - 1;
        }
        return s.substring(0, lo).trim() + e;
    }

    /** Ajusta a {@code lines} renglones; el último con "…" si sobra texto. */
    List<String> wrap(BaseFont f, float size, String s, float max, int lines) {
        List<String> out = new ArrayList<>();
        if (s.isBlank()) return out;
        String[] words = s.split(" ");
        String cur = "";
        int i = 0;
        while (i < words.length) {
            String next = cur.isEmpty() ? words[i] : cur + " " + words[i];
            if (f.getWidthPoint(next, size) <= max) { cur = next; i++; continue; }
            if (cur.isEmpty()) { cur = fit(f, size, words[i], max); i++; }
            out.add(cur);
            cur = "";
            if (out.size() == lines) break;
        }
        if (out.size() < lines && !cur.isEmpty()) {
            out.add(cur);
        } else if (i < words.length && !out.isEmpty()) {
            String last = out.remove(out.size() - 1);
            out.add(fit(f, size, last + " " + String.join(" ", java.util.Arrays.copyOfRange(words, i, words.length)), max));
        }
        return out;
    }
}
