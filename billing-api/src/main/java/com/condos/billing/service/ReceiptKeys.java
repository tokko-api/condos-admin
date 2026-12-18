package com.condos.billing.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.regex.Pattern;

/**
 * S2-04 (SEC-04): billing solo acepta comprobantes cuya key la emitió board-api para ESA org (y, en pagos,
 * para ESA unidad). Cierra el ciclo de "unitId en la key": una key de otra unidad u org → 400.
 * Formato: {@code orgs/{orgId}/payment-receipt/{unitId}/{uuidv4}.{ext}} y
 * {@code orgs/{orgId}/boards/{boardId}/expense-receipt/{uuidv4}.{ext}} (S8-02). Vacío/null = sin comprobante (opcional).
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

    /**
     * S8-02 (ARQ-50): el comprobante de un egreso NUEVO debe haberse emitido para ESE condominio
     * ({@code orgs/{orgId}/boards/{boardId}/expense-receipt/...}); una key legada o de otro board → 400.
     */
    public static void requireExpenseReceipt(String orgId, String boardId, String key) {
        requireBoardFile(orgId, boardId, "expense-receipt", key, "Comprobante inválido para este condominio");
    }

    /** S8-02: el acta de una cuota extraordinaria, igual que el comprobante de egreso. */
    public static void requireChargeAct(String orgId, String boardId, String key) {
        requireBoardFile(orgId, boardId, "charge-act", key, "Acta inválida para este condominio");
    }

    private static void requireBoardFile(String orgId, String boardId, String purpose, String key, String msg) {
        if (key == null || key.isBlank()) return;
        if (!isOid(orgId) || !isOid(boardId)
                || !Pattern.matches("^orgs/" + orgId + "/boards/" + boardId + "/" + purpose + "/" + TAIL, key)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
        }
    }

    private static boolean isOid(String v) {
        return v != null && OID.matcher(v).matches();
    }
}
