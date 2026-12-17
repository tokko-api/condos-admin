package com.condos.shared.security;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * S3-16 (D9 de Jorge, NIST 800-63B): política mínima de contraseñas, sin reglas de composición.
 * <ul>
 *   <li>10 a 128 caracteres (sin contar espacios al inicio o al final).</li>
 *   <li>No está en la lista de contraseñas comunes embebida ni es un solo carácter repetido.</li>
 *   <li>No contiene el correo ni su parte local (si tiene 3 caracteres o más).</li>
 * </ul>
 * Se aplica en el alta de cuentas, en {@code PATCH /auth/me/password} y en los cambios hechos por un administrador.
 */
public final class PasswordPolicy {

    public static final int MIN = 10;
    public static final int MAX = 128;
    public static final String TOO_SHORT = "La contraseña debe tener al menos 10 caracteres.";
    public static final String TOO_LONG = "La contraseña admite hasta 128 caracteres.";
    public static final String COMMON = "Esa contraseña es muy común. Elige otra.";
    public static final String HAS_EMAIL = "La contraseña no puede contener tu correo.";

    private static final Set<String> COMMON_PASSWORDS = load();

    private PasswordPolicy() {}

    /** Motivo del rechazo, o vacío si la contraseña cumple. */
    public static Optional<String> violation(String password, String email) {
        String p = password == null ? "" : password.trim();
        if (p.length() < MIN) return Optional.of(TOO_SHORT);
        if (p.length() > MAX) return Optional.of(TOO_LONG);
        String lower = p.toLowerCase(Locale.ROOT);
        if (COMMON_PASSWORDS.contains(lower) || lower.chars().distinct().count() == 1) return Optional.of(COMMON);
        if (email != null && !email.isBlank()) {
            String e = email.trim().toLowerCase(Locale.ROOT);
            int at = e.indexOf('@');
            String local = at > 0 ? e.substring(0, at) : e;
            if (lower.contains(e) || (local.length() >= 3 && lower.contains(local))) return Optional.of(HAS_EMAIL);
        }
        return Optional.empty();
    }

    static Set<String> common() {
        return COMMON_PASSWORDS;
    }

    private static Set<String> load() {
        try (InputStream in = PasswordPolicy.class.getResourceAsStream("/security/common-passwords.txt")) {
            if (in == null) throw new IllegalStateException("Falta security/common-passwords.txt");
            Set<String> out = new HashSet<>();
            try (var r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String w = line.trim().toLowerCase(Locale.ROOT);
                    if (!w.isEmpty() && !w.startsWith("#")) out.add(w);
                }
            }
            return Collections.unmodifiableSet(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
