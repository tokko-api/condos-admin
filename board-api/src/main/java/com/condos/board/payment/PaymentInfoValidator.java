package com.condos.board.payment;

import java.util.regex.Pattern;

/**
 * S3-04 (criterios de Seguridad 3): validación en el servidor (manda sobre la del cliente).
 * <ul>
 *   <li>clabe: {@link Clabe#check} → "La CLABE no es válida".</li>
 *   <li>bankName / accountHolder: 2–120 caracteres, sin caracteres de control ni {@code < >}.</li>
 *   <li>instructions: opcional, ≤ 500, texto plano: sin caracteres de control (salvo salto de línea) y
 *       <b>sin URLs</b> ({@code http(s)://}, {@code www.} ni dominios): un enlace en "cómo pagar" es phishing.</li>
 * </ul>
 */
public final class PaymentInfoValidator {

    public static final String INVALID_CLABE = "La CLABE no es válida";
    static final Pattern URL = Pattern.compile(
            "(?i)(https?://|www\\.|\\b[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(com|mx|net|org|io|app|co|info|biz|me|ly|link|site|online|xyz|shop|store|page|dev|gob|edu)\\b)");

    private PaymentInfoValidator() {}

    public static void validate(PaymentInfoRequest r) {
        if (r == null) throw new PaymentInfoValidationException("clabe", INVALID_CLABE);
        if (Clabe.check(r.clabe) != Clabe.Result.VALID) {
            throw new PaymentInfoValidationException("clabe", INVALID_CLABE);
        }
        name("bankName", r.bankName, "Escribe el nombre del banco (2 a 120 caracteres).");
        name("accountHolder", r.accountHolder, "Escribe el titular de la cuenta (2 a 120 caracteres).");
        if (r.instructions != null) {
            if (r.instructions.length() > 500) {
                throw new PaymentInfoValidationException("instructions", "Las instrucciones admiten hasta 500 caracteres.");
            }
            for (int i = 0; i < r.instructions.length(); i++) {
                char c = r.instructions.charAt(i);
                if (Character.isISOControl(c) && c != '\n') {
                    throw new PaymentInfoValidationException("instructions", "Las instrucciones deben ser texto simple.");
                }
            }
            if (URL.matcher(r.instructions).find()) {
                throw new PaymentInfoValidationException("instructions", "Las instrucciones no pueden incluir enlaces.");
            }
        }
    }

    private static void name(String field, String v, String msg) {
        if (v == null) throw new PaymentInfoValidationException(field, msg);
        String t = v.trim();
        if (t.length() < 2 || t.length() > 120) throw new PaymentInfoValidationException(field, msg);
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isISOControl(c) || c == '<' || c == '>') throw new PaymentInfoValidationException(field, msg);
        }
    }
}
