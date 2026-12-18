package com.condos.board.evidence;

import org.springframework.http.HttpStatus;

import java.util.regex.Pattern;

/**
 * S8-01: motivo para retirar una evidencia. Mismas reglas que {@code RejectionReason} de billing-api (S5-01):
 * texto plano de 3 a 300 caracteres tras recortar, sin enlaces, etiquetas, controles ni caracteres invisibles.
 */
public final class RemovalReason {

    public static final int MIN = 3;
    public static final int MAX = 300;

    private static final Pattern URL = Pattern.compile(
            "(?i)(\\b[a-z][a-z0-9+.-]*://|\\bwww\\.|\\b[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(com|net|org|mx|io|co|ly|me|info|biz|app|dev|link|xyz|gl|site)\\b)");
    private static final Pattern MARKUP_OR_CONTROL = Pattern.compile("[<>]|[\\p{Cntrl}&&[^\\n\\t]]|\\p{Cf}");

    private RemovalReason() {}

    /** Motivo recortado o 400 con {@code REASON_REQUIRED} (vacío) / {@code REASON_INVALID}. */
    public static String validate(String raw) {
        String r = raw == null ? "" : raw.strip();
        if (r.isEmpty()) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", "El motivo es obligatorio");
        }
        if (r.length() < MIN || r.length() > MAX || URL.matcher(r).find() || MARKUP_OR_CONTROL.matcher(r).find()) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "REASON_INVALID",
                    "El motivo debe ser texto plano de " + MIN + " a " + MAX + " caracteres, sin enlaces");
        }
        return r;
    }
}
