package com.condos.board.files;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** S2-04 / QA-S2-04c/f: detección por magic bytes (lo declarado por el cliente se ignora). */
class FileTypeSnifferTest {

    @Test
    void allowedTypes() {
        assertThat(FileTypeSniffer.detect(TestFiles.pdf())).contains(FileTypeSniffer.PDF);
        assertThat(FileTypeSniffer.detect(TestFiles.png())).contains(FileTypeSniffer.PNG);
        assertThat(FileTypeSniffer.detect(TestFiles.jpeg())).contains(FileTypeSniffer.JPEG);
        assertThat(FileTypeSniffer.detect(TestFiles.webp())).contains(FileTypeSniffer.WEBP);
        assertThat(FileTypeSniffer.detect(TestFiles.docx())).contains(FileTypeSniffer.DOCX);
    }

    @Test
    void rejectedTypes() {
        assertThat(FileTypeSniffer.detect(TestFiles.html())).isEmpty();          // .html renombrado a .png
        assertThat(FileTypeSniffer.detect(TestFiles.svg())).isEmpty();
        assertThat(FileTypeSniffer.detect(TestFiles.ole())).isEmpty();           // DOC (OLE)
        assertThat(FileTypeSniffer.detect(new byte[0])).isEmpty();               // vacío
        assertThat(FileTypeSniffer.detect(null)).isEmpty();
        assertThat(FileTypeSniffer.detect(TestFiles.zip("a.txt"))).isEmpty();   // ZIP que no es DOCX
        assertThat(FileTypeSniffer.detect(TestFiles.zip("[Content_Types].xml"))).isEmpty();
        assertThat(FileTypeSniffer.detect("<?xml version=\"1.0\"?><a/>".getBytes())).isEmpty();
    }

    @Test
    void zipBombIsRejected() throws Exception {
        var out = new ByteArrayOutputStream();
        try (var z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry("[Content_Types].xml"));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("word/document.xml"));
            byte[] zeros = new byte[1024 * 1024];
            for (int i = 0; i < 51; i++) z.write(zeros); // 51 MB descomprimidos
            z.closeEntry();
        }
        assertThat(FileTypeSniffer.detect(out.toByteArray())).isEmpty();
    }

    @Test
    void tooManyEntriesIsRejected() {
        String[] names = new String[1_002];
        names[0] = "[Content_Types].xml";
        names[1] = "word/document.xml";
        for (int i = 2; i < names.length; i++) names[i] = "f" + i;
        assertThat(FileTypeSniffer.detect(TestFiles.zip(names))).isEmpty();
    }
}
