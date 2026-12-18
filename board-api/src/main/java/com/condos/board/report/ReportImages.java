package com.condos.board.report;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Iterator;

/**
 * S8-03 (BE-8.6): fotos del reporte. Se leen de MinIO (en el servidor; nunca hay enlaces públicos), se reducen a
 * ≤ {@value #MAX_SIDE} px y se recomprimen a JPEG q≈0.75 respetando la orientación EXIF (fotos de celular).
 * WEBP lo lee el plugin de TwelveMonkeys (imageio-webp). Si una foto no se puede leer → {@code null} y el PDF pone
 * el recuadro "Foto disponible en Condomina".
 */
@Slf4j
@Component
public class ReportImages {

    public static final int MAX_SIDE = 480;
    static final long MAX_BYTES = 10L * 1024 * 1024;

    private final MinioClient storage;
    private final String bucket;

    public ReportImages(MinioClient storage, @Value("${minio.bucket}") String bucket) {
        this.storage = storage;
        this.bucket = bucket;
    }

    /** JPEG listo para el PDF o null si no se pudo leer. */
    public byte[] load(String key) {
        try (InputStream in = storage.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            return prepare(in.readNBytes((int) MAX_BYTES));
        } catch (Exception ex) {
            log.error("Unhandled exception", ex); // degradado: recuadro "Foto disponible en Condomina"
            return null;
        }
    }

    /** Decodifica (con submuestreo para no cargar 12 MP completos), orienta, reduce y codifica en JPEG. */
    static byte[] prepare(byte[] data) throws Exception {
        int orientation = ExifOrientation.read(data);
        BufferedImage src;
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                ImageReadParam param = reader.getDefaultReadParam();
                int sub = Math.max(1, Math.max(w, h) / (MAX_SIDE * 2));
                param.setSourceSubsampling(sub, sub, 0, 0);
                src = reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
        if (src == null) return null;
        BufferedImage oriented = orient(src, orientation);
        double scale = Math.min(1.0, (double) MAX_SIDE / Math.max(oriented.getWidth(), oriented.getHeight()));
        int tw = Math.max(1, (int) Math.round(oriented.getWidth() * scale));
        int th = Math.max(1, (int) Math.round(oriented.getHeight() * scale));
        BufferedImage out = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(java.awt.Color.WHITE); // PNG con transparencia → fondo blanco
            g.fillRect(0, 0, tw, th);
            g.drawImage(oriented, 0, 0, tw, th, null);
        } finally {
            g.dispose();
        }
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
            writer.setOutput(ios);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(0.75f);
            writer.write(null, new IIOImage(out, null, null), p);
        } finally {
            writer.dispose();
        }
        return bos.toByteArray();
    }

    /** Aplica la orientación EXIF (1–8) para que la foto se vea como la tomó el celular. */
    static BufferedImage orient(BufferedImage img, int o) {
        if (o <= 1 || o > 8) return img;
        int w = img.getWidth(), h = img.getHeight();
        boolean swap = o >= 5;
        AffineTransform t = new AffineTransform();
        switch (o) {
            case 2 -> { t.translate(w, 0); t.scale(-1, 1); }
            case 3 -> { t.translate(w, h); t.rotate(Math.PI); }
            case 4 -> { t.translate(0, h); t.scale(1, -1); }
            case 5 -> { t.rotate(Math.PI / 2); t.scale(1, -1); }
            case 6 -> { t.translate(h, 0); t.rotate(Math.PI / 2); }
            case 7 -> { t.scale(-1, 1); t.translate(-h, 0); t.translate(0, w); t.rotate(3 * Math.PI / 2); }
            case 8 -> { t.translate(0, w); t.rotate(3 * Math.PI / 2); }
            default -> { return img; }
        }
        BufferedImage out = new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.drawImage(img, t, null);
        } finally {
            g.dispose();
        }
        return out;
    }
}
