package com.condos.billing.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.regex.Pattern;

/**
 * S2-04 (SEC-04): billing solo acepta comprobantes cuya key la emitió board-api para ESA org (y, en pagos,
 * para ESA unidad). Cierra el ciclo de "unitId en la key": una key de otra unidad u org → 400.
 * Formato: {@code orgs/{orgId}/payment-receipt/{unitId}/{uuidv4}.{ext}} y
 * {@code orgs/{orgId}/expense-receipt/{uuidv4}.{ext}}. Vacío/null = sin comprobante (opcional).
 */
public final class ReceiptKeys {

    private static final String TAIL = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.(pdf|png|jpg|webp|docx)$";
    private static final Pattern OID = Pattern.compile("^[0-9a-f]{24}$");

    private ReceiptKeys() {}

    public static void requirePaymentReceipt(String orgId, String unitId, String key) {
        if (key == null || key.isBlank()) return;
        if (!isOid(orgId) || !isOid(unitId)
                || !Pattern.matches("^orgs/" + orgId + "/payment-receipt/" + unitId + "/" + TAIL, key)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Comprobante inválido para esta unidad");
        }
    }

    public static void requireExpenseReceipt(String orgId, String key) {
        if (key == null || key.isBlank()) return;
        if (!isOid(orgId) || !Pattern.matches("^orgs/" + orgId + "/expense-receipt/" + TAIL, key)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Comprobante inválido para esta organización");
        }
    }

    private static boolean isOid(String v) {
        return v != null && OID.matcher(v).matches();
    }
}
