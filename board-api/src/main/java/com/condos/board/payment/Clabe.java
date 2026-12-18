package com.condos.board.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * S3-04 (A5): validación de CLABE (Banxico). Misma implementación que {@code frontend/lib/clabe.ts}; los dos
 * leen {@code clabe-banks.json} y los vectores {@code clabe-vectors.json} (copias idénticas, verificadas por SHA-256).
 * <ul>
 *   <li>Exactamente 18 caracteres ASCII {@code '0'..'9'}: no usa {@code \d} ni {@code Character.isDigit}, así
 *       que rechaza dígitos Unicode; no hace trim (la máscara del cliente normaliza).</li>
 *   <li>Dígito verificador: pesos 3-7-1 sobre los 17 primeros, DV = (10 − Σ(d·p mod 10) mod 10) mod 10.</li>
 *   <li>Los 3 primeros dígitos deben estar en el catálogo (el código 000 no existe).</li>
 * </ul>
 */
public final class Clabe {

    public enum Result { VALID, FORMAT, LENGTH, CHECK_DIGIT, UNKNOWN_BANK }

    private static final int[] WEIGHTS = {3, 7, 1};
    private static final Map<String, String> BANKS = loadBanks();

    private Clabe() {}

    public static Result check(String clabe) {
        if (clabe == null) return Result.LENGTH;
        for (int i = 0; i < clabe.length(); i++) {
            char c = clabe.charAt(i);
            if (c < '0' || c > '9') return Result.FORMAT;
        }
        if (clabe.length() != 18) return Result.LENGTH;
        if (checkDigit(clabe) != clabe.charAt(17) - '0') return Result.CHECK_DIGIT;
        if (!BANKS.containsKey(clabe.substring(0, 3))) return Result.UNKNOWN_BANK;
        return Result.VALID;
    }

    public static boolean isValid(String clabe) {
        return check(clabe) == Result.VALID;
    }

    /** DV de los primeros 17 dígitos (ya validados como ASCII). */
    static int checkDigit(String digits) {
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += ((digits.charAt(i) - '0') * WEIGHTS[i % 3]) % 10;
        }
        return (10 - (sum % 10)) % 10;
    }

    /** Banco sugerido por los 3 primeros dígitos. */
    public static Optional<String> bankName(String clabe) {
        if (clabe == null || clabe.length() < 3) return Optional.empty();
        return Optional.ofNullable(BANKS.get(clabe.substring(0, 3)));
    }

    /** Últimos 4 dígitos ("****1234" en la UI); nunca se loguea la CLABE completa. */
    public static String last4(String clabe) {
        if (clabe == null || clabe.length() < 4) return null;
        return clabe.substring(clabe.length() - 4);
    }

    static Map<String, String> banks() {
        return BANKS;
    }

    private static Map<String, String> loadBanks() {
        try (InputStream in = Clabe.class.getResourceAsStream("/payment/clabe-banks.json")) {
            if (in == null) throw new IllegalStateException("Falta payment/clabe-banks.json");
            JsonNode node = new ObjectMapper().readTree(in).get("banks");
            Map<String, String> out = new LinkedHashMap<>();
            node.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
            return Collections.unmodifiableMap(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
