package com.condos.board.files;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Contenidos mínimos con magic bytes reales para los tests de S2-04. */
final class TestFiles {
    private TestFiles() {}

    static byte[] pdf() { return "%PDF-1.7\n%test\n".getBytes(StandardCharsets.US_ASCII); }
    static byte[] png() { return new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13}; }
    static byte[] jpeg() { return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16}; }
    static byte[] webp() { return new byte[]{'R', 'I', 'F', 'F', 1, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '}; }
    static byte[] html() { return "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8); }
    static byte[] svg() { return "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>x</script></svg>".getBytes(StandardCharsets.UTF_8); }
    static byte[] ole() { return new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1}; }

    static byte[] zip(String... names) {
        try {
            var out = new ByteArrayOutputStream();
            try (var z = new ZipOutputStream(out)) {
                for (String n : names) {
                    z.putNextEntry(new ZipEntry(n));
                    z.write("<x/>".getBytes(StandardCharsets.UTF_8));
                    z.closeEntry();
                }
            }
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] docx() { return zip("[Content_Types].xml", "word/document.xml"); }

    static byte[] pdfOfSize(int size) {
        byte[] b = new byte[size];
        byte[] head = pdf();
        System.arraycopy(head, 0, b, 0, head.length);
        return b;
    }
}
