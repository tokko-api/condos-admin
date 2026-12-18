package com.condos.board.payment;

import java.text.Normalizer;
import java.util.Locale;

/**
 * S3-04: referencia de pago a partir de {@code Unit.identifier} (no existe un campo de torre): sin acentos,
 * mayúsculas, solo {@code [A-Z0-9 -]}, espacios colapsados y máximo 40 caracteres (límite del concepto SPEI).
 * Sin identificador usable → {@code "UNIDAD-" + últimos 6 del id}.
 */
public final class PaymentReference {

    static final int MAX = 40;

    private PaymentReference() {}

    public static String of(String identifier, String unitId) {
        String base = identifier == null ? "" : Normalizer.normalize(identifier, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9 -]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (base.length() > MAX) base = base.substring(0, MAX).trim();
        if (!base.isEmpty()) return base;
        String id = unitId == null ? "" : unitId.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        return "UNIDAD-" + (id.length() > 6 ? id.substring(id.length() - 6) : id);
    }
}
