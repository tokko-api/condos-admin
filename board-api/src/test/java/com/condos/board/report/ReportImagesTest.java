package com.condos.board.report;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** S8-03 (BE-8.6): orientación EXIF, reducción a ≤ 480 px, JPEG de salida y lectura de WEBP. */
class ReportImagesTest {

    /** JPEG de w×h con la etiqueta EXIF Orientation indicada (APP1 insertado tras SOI). */
    static byte[] jpeg(int w, int h, int orientation) throws Exception {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var bos = new ByteArrayOutputStream();
        ImageIO.write(img, "jpeg", bos);
        byte[] raw = bos.toByteArray();
        if (orientation <= 1) return raw;
        byte[] tiff = {'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0, 0, 0, 0, 0, 0, 0};
        int len = 2 + 6 + tiff.length;
        var out = new ByteArrayOutputStream();
        out.write(raw, 0, 2);
        out.write(new byte[]{(byte) 0xFF, (byte) 0xE1, (byte) (len >> 8), (byte) len, 'E', 'x', 'i', 'f', 0, 0});
        out.write(tiff);
        out.write(raw, 2, raw.length - 2);
        return out.toByteArray();
    }

    static BufferedImage decode(byte[] b) throws Exception { return ImageIO.read(new ByteArrayInputStream(b)); }

    @Test
    void readsExifOrientation() throws Exception {
        assertThat(ExifOrientation.read(jpeg(8, 4, 6))).isEqualTo(6);
        assertThat(ExifOrientation.read(jpeg(8, 4, 1))).isEqualTo(1);
        assertThat(ExifOrientation.read(new byte[]{1, 2, 3})).isEqualTo(1);
        assertThat(ExifOrientation.read(null)).isEqualTo(1);
    }

    @Test
    void rotatesPhonePhotosAndShrinks() throws Exception {
        var out = decode(ReportImages.prepare(jpeg(1600, 800, 6))); // apaisada en el archivo, vertical en el celular
        assertThat(out.getWidth()).isLessThan(out.getHeight());
        assertThat(Math.max(out.getWidth(), out.getHeight())).isLessThanOrEqualTo(ReportImages.MAX_SIDE);
        var same = decode(ReportImages.prepare(jpeg(40, 20, 1)));
        assertThat(same.getWidth()).isEqualTo(40); // nunca se amplía
        for (int o = 2; o <= 8; o++) {
            var r = decode(ReportImages.prepare(jpeg(40, 20, o)));
            assertThat(r.getWidth() > r.getHeight()).as("orientación %d", o).isEqualTo(o < 5);
        }
    }

    @Test
    void readsWebpAndRejectsGarbage() throws Exception {
        // WEBP sin pérdida de 1×1 (lo lee el plugin de TwelveMonkeys)
        byte[] webp = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==");
        var out = decode(ReportImages.prepare(webp));
        assertThat(out.getWidth()).isEqualTo(1);
        assertThat(ReportImages.prepare("%PDF-1.4".getBytes())).isNull();
    }
}
