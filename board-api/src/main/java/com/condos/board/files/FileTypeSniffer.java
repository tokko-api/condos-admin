package com.condos.board.files;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * S2-04 (SEC-04): detección del tipo REAL por magic bytes, sin dependencias nuevas. El content-type
 * declarado por el cliente se ignora. Lista blanca: PDF, PNG, JPEG, WEBP y DOCX.
 * DOC (OLE) se rechaza (macros). SVG, HTML, XML, vacíos y cualquier otro → vacío (400).
 * DOCX: ZIP con {@code [Content_Types].xml} y {@code word/document.xml}, leído con tope de
 * {@value #MAX_ZIP_ENTRIES} entradas y {@value #MAX_UNZIPPED_BYTES} bytes descomprimidos (zip bomb).
 */
public final class FileTypeSniffer {

    public record DetectedType(String mime, String ext) {}

    public static final DetectedType PDF = new DetectedType("application/pdf", "pdf");
    public static final DetectedType PNG = new DetectedType("image/png", "png");
    public static final DetectedType JPEG = new DetectedType("image/jpeg", "jpg");
    public static final DetectedType WEBP = new DetectedType("image/webp", "webp");
    public static final DetectedType DOCX = new DetectedType(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx");

    static final int MAX_ZIP_ENTRIES = 1_000;
    static final long MAX_UNZIPPED_BYTES = 50L * 1024 * 1024;

    private FileTypeSniffer() {}

    public static Optional<DetectedType> detect(byte[] data) {
        if (data == null || data.length < 4) return Optional.empty();
        if (startsWith(data, 0, new byte[]{'%', 'P', 'D', 'F', '-'})) return Optional.of(PDF);
        if (startsWith(data, 0, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A})) return Optional.of(PNG);
        if (startsWith(data, 0, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})) return Optional.of(JPEG);
        if (data.length >= 12 && startsWith(data, 0, new byte[]{'R', 'I', 'F', 'F'})
                && startsWith(data, 8, new byte[]{'W', 'E', 'B', 'P'})) return Optional.of(WEBP);
        if (startsWith(data, 0, new byte[]{'P', 'K', 0x03, 0x04}) && isDocx(data)) return Optional.of(DOCX);
        return Optional.empty();
    }

    private static boolean isDocx(byte[] data) {
        boolean contentTypes = false;
        boolean document = false;
        long total = 0;
        int entries = 0;
        byte[] buf = new byte[8192];
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (++entries > MAX_ZIP_ENTRIES) return false;
                String name = e.getName();
                if ("[Content_Types].xml".equals(name)) contentTypes = true;
                if ("word/document.xml".equals(name)) document = true;
                int n;
                while ((n = zin.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_UNZIPPED_BYTES) return false;
                }
            }
        } catch (IOException | IllegalArgumentException ex) {
            return false;
        }
        return contentTypes && document;
    }

    private static boolean startsWith(byte[] data, int offset, byte[] magic) {
        if (data.length < offset + magic.length) return false;
        for (int i = 0; i < magic.length; i++) {
            if (data[offset + i] != magic[i]) return false;
        }
        return true;
    }

    /** Lee el stream completo (el tamaño ya viene acotado por multipart y por el servicio). */
    static byte[] readAll(InputStream in) throws IOException {
        return in.readAllBytes();
    }
}
