package com.condos.board.report;

import com.lowagie.text.Document;
import com.lowagie.text.PageSize;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfWriter;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * S11-06 (BE-11.6-3): marco común de los PDFs para el comité, extraído de {@link WorkReportPdf} sin cambiar su
 * dibujo. Carta vertical 612×792, márgenes 54 pt, Helvetica CP1252 sin incrustar, solo negro y grises (#000, #333,
 * #666, borde #999, relleno #EEE); encabezado repetido desde la página 2, pie "Generado el … por …" / "Página i de n"
 * en todas, tablas de filas de 18 pt con cebra. Se dibuja dos veces: la primera solo cuenta páginas.
 */
public abstract class PdfFrame {

    public static final float W = 612, H = 792, M = 54;
    static final float TOP = H - M;            // 738
    static final float BOTTOM = M + 12;        // 66: por encima del pie
    static final float CONTENT_W = W - 2 * M;  // 504
    static final float ROW = 18;

    static final Color BLACK = new Color(0x00, 0x00, 0x00);
    static final Color DARK = new Color(0x33, 0x33, 0x33);
    static final Color MID = new Color(0x66, 0x66, 0x66);
    static final Color BORDER = new Color(0x99, 0x99, 0x99);
    static final Color FILL = new Color(0xEE, 0xEE, 0xEE);

    protected final BaseFont regular;
    protected final BaseFont bold;

    protected PdfFrame() {
        try {
            regular = BaseFont.createFont(BaseFont.HELVETICA, BaseFont.CP1252, BaseFont.NOT_EMBEDDED);
            bold = BaseFont.createFont(BaseFont.HELVETICA_BOLD, BaseFont.CP1252, BaseFont.NOT_EMBEDDED);
        } catch (Exception ex) {
            throw new IllegalStateException("No se pudieron cargar las fuentes del PDF", ex);
        }
    }

    /**
     * Dibuja el documento dos veces (la primera, a un flujo nulo, solo cuenta páginas para "Página i de n").
     * @param title  título del documento (metadatos)
     * @param drawer dibuja con el lienzo de la pasada; recibe el total de páginas (0 en la primera pasada)
     */
    protected byte[] twoPass(String title, Function<Pass, Page> drawer) {
        int pages = draw(title, drawer, OutputStream.nullOutputStream(), 0);
        var out = new ByteArrayOutputStream();
        draw(title, drawer, out, pages);
        return out.toByteArray();
    }

    /** Datos de una pasada para construir el lienzo. */
    public record Pass(PdfContentByte cb, Document doc, int total) {}

    private int draw(String title, Function<Pass, Page> drawer, OutputStream os, int total) {
        Document doc = new Document(PageSize.LETTER, M, M, M, M);
        try {
            PdfWriter writer = PdfWriter.getInstance(doc, os);
            doc.addTitle(title);
            doc.addCreator("Condomina");
            doc.open();
            Page page = drawer.apply(new Pass(writer.getDirectContent(), doc, total));
            page.footer();
            int n = writer.getPageNumber();
            doc.close();
            return n;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("No se pudo generar el PDF", ex);
        }
    }

    /** Lienzo de una pasada: posición vertical, página actual y primitivas de dibujo. */
    protected abstract class Page {
        protected final PdfContentByte cb;
        protected final Document doc;
        protected final int total;
        protected int page = 1;
        protected float y;

        protected Page(PdfContentByte cb, Document doc, int total) {
            this.cb = cb;
            this.doc = doc;
            this.total = total;
        }

        protected Page(Pass p) {
            this(p.cb(), p.doc(), p.total());
        }

        /** Texto del encabezado corto repetido desde la página 2 ("{Condominio} · Reporte … · {periodo}"). */
        protected abstract String runningHeader();

        /** Texto izquierdo del pie ("Generado el … por …"). */
        protected abstract String footerText();

        protected void newPage() {
            footer();
            doc.newPage();
            page++;
            text(regular, 9, MID, M, TOP - 9, fit(regular, 9, runningHeader(), CONTENT_W));
            line(TOP - 16);
            y = TOP - 24;
        }

        protected void footer() {
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.5f);
            cb.moveTo(M, M);
            cb.lineTo(W - M, M);
            cb.stroke();
            text(regular, 9, MID, M, M - 14, fit(regular, 9, footerText(), CONTENT_W - 90));
            textRight(regular, 9, MID, W - M, M - 14, "Página " + page + " de " + Math.max(total, page));
        }

        protected void header(float[] cols, String[] labels) {
            for (int i = 0; i < cols.length; i++) text(bold, 9, BLACK, cols[i] + 4, y - 13, labels[i]);
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.75f);
            cb.moveTo(M, y - ROW);
            cb.lineTo(W - M, y - ROW);
            cb.stroke();
            y -= ROW;
        }

        protected void row(float[] cols, float[] widths, int i, String... cells) {
            if (i % 2 == 0) {
                cb.setColorFill(FILL);
                cb.rectangle(M, y - ROW, CONTENT_W, ROW);
                cb.fill();
            }
            for (int c = 0; c < cells.length; c++) text(regular, 9, BLACK, cols[c] + 4, y - 13, fit(regular, 9, cells[c], widths[c] - 4));
            y -= ROW;
        }

        protected void box(float x, float by, float w, float h, boolean filled) {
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

        protected void line(float ly) {
            cb.setColorStroke(BORDER);
            cb.setLineWidth(0.75f);
            cb.moveTo(M, ly);
            cb.lineTo(W - M, ly);
            cb.stroke();
        }

        protected void text(BaseFont f, float size, Color c, float x, float ty, String s) { show(f, size, c, x, ty, s, PdfContentByte.ALIGN_LEFT); }
        protected void textRight(BaseFont f, float size, Color c, float x, float ty, String s) { show(f, size, c, x, ty, s, PdfContentByte.ALIGN_RIGHT); }
        protected void textCenter(BaseFont f, float size, Color c, float x, float ty, String s) { show(f, size, c, x, ty, s, PdfContentByte.ALIGN_CENTER); }

        protected void show(BaseFont f, float size, Color c, float x, float ty, String s, int align) {
            cb.beginText();
            cb.setFontAndSize(f, size);
            cb.setColorFill(c);
            cb.showTextAligned(align, s, x, ty, 0);
            cb.endText();
        }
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
