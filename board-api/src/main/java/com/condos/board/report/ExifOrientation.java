package com.condos.board.report;

/**
 * S8-03 (BE-8.6): lee la etiqueta EXIF Orientation (0x0112) de un JPEG sin dependencias. Recorre los segmentos hasta
 * APP1 "Exif", interpreta el encabezado TIFF (II/MM) y busca la etiqueta en IFD0. Cualquier cosa rara → 1 (normal).
 */
public final class ExifOrientation {

    private ExifOrientation() {}

    public static int read(byte[] d) {
        try {
            if (d == null || d.length < 4 || (d[0] & 0xFF) != 0xFF || (d[1] & 0xFF) != 0xD8) return 1;
            int i = 2;
            while (i + 4 <= d.length) {
                if ((d[i] & 0xFF) != 0xFF) return 1;
                int marker = d[i + 1] & 0xFF;
                if (marker == 0xDA || marker == 0xD9) return 1; // inicio de datos de imagen: ya no hay EXIF
                int len = ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
                if (len < 2 || i + 2 + len > d.length) return 1;
                if (marker == 0xE1 && len >= 16 && d[i + 4] == 'E' && d[i + 5] == 'x' && d[i + 6] == 'i' && d[i + 7] == 'f') {
                    return fromTiff(d, i + 10, i + 2 + len);
                }
                i += 2 + len;
            }
        } catch (RuntimeException ex) {
            return 1;
        }
        return 1;
    }

    private static int fromTiff(byte[] d, int t, int end) {
        boolean le = d[t] == 'I' && d[t + 1] == 'I';
        if (!le && !(d[t] == 'M' && d[t + 1] == 'M')) return 1;
        int ifd = t + u32(d, t + 4, le);
        if (ifd + 2 > end) return 1;
        int n = u16(d, ifd, le);
        for (int k = 0; k < n; k++) {
            int e = ifd + 2 + k * 12;
            if (e + 12 > end) return 1;
            if (u16(d, e, le) == 0x0112) {
                int v = u16(d, e + 8, le);
                return v >= 1 && v <= 8 ? v : 1;
            }
        }
        return 1;
    }

    private static int u16(byte[] d, int i, boolean le) {
        return le ? (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8) : ((d[i] & 0xFF) << 8) | (d[i + 1] & 0xFF);
    }

    private static int u32(byte[] d, int i, boolean le) {
        return le ? (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8) | ((d[i + 2] & 0xFF) << 16) | ((d[i + 3] & 0xFF) << 24)
                : ((d[i] & 0xFF) << 24) | ((d[i + 1] & 0xFF) << 16) | ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
    }
}
