package com.condos.billing.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.regex.Pattern;

/**
 * S5-01 (S3-08): motivo de rechazo de un pago. Lo verá el condómino, así que es texto plano y acotado:
 * obligatorio, 3–300 caracteres (tras recortar espacios), sin URLs, sin etiquetas HTML, caracteres de control ni de formato invisibles
 * (\p{Cf}: U+200B, U+202E…; S5-REV-02). Se permiten saltos de línea y tabuladores.
 */
public final class RejectionReason {

    public static final int MIN = 3;
    public static final int MAX = 300;

    private static final Pattern URL = Pattern.compile(
            "(?i)(\\b[a-z][a-z0-9+.-]*://|\\bwww\\.|\\b[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(com|net|org|mx|io|co|ly|me|info|biz|app|dev|link|xyz|gl|site)\\b)");
    private static final Pattern MARKUP_OR_CONTROL = Pattern.compile("[<>]|[\\p{Cntrl}&&[^\\n\\t]]|\\p{Cf}");

    private RejectionReason() {}

    /** Devuelve el motivo recortado o lanza 400 con un mensaje seguro de mostrar. */
    public static String validate(String raw) {
        String r = raw == null ? "" : raw.strip();
        if (r.length() < MIN || r.length() > MAX) {
            throw bad("El motivo de rechazo es obligatorio y debe tener entre " + MIN + " y " + MAX + " caracteres");
        }
        if (URL.matcher(r).find()) {
            throw bad("El motivo de rechazo no puede incluir enlaces");
        }
        if (MARKUP_OR_CONTROL.matcher(r).find()) {
            throw bad("El motivo de rechazo debe ser texto plano");
        }
        return r;
    }

    private static ResponseStatusException bad(String msg) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
    }
}
