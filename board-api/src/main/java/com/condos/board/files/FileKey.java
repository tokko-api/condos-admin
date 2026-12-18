package com.condos.board.files;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S2-04 (SEC-04): key de objeto GENERADA POR EL SERVIDOR.
 * <ul>
 *   <li>{@code orgs/{orgId}/payment-receipt/{unitId}/{uuidv4}.{ext}}</li>
 *   <li>{@code orgs/{orgId}/{purpose}/{uuidv4}.{ext}} para los demás propósitos (key legada, sin board)</li>
 *   <li>S8-02 (ARQ-50): {@code orgs/{orgId}/boards/{boardId}/{purpose}/{uuidv4}.{ext}} para
 *       {@code expense-receipt|announcement|task-attachment|charge-act} cuando el recurso es de un condominio.</li>
 * </ul>
 * La regex está anclada y se evalúa ANTES de tocar el almacenamiento: rechaza por construcción
 * {@code ..}, {@code %2e}, {@code //}, {@code \}, mayúsculas y longitudes mayores a {@value #MAX_LENGTH}.
 */
public record FileKey(String orgId, FilePurpose purpose, String unitId, String boardId, String uuid, String ext) {

    public static final int MAX_LENGTH = 512;
    public static final String PREFIX = "orgs/";

    private static final String OID = "[0-9a-f]{24}";
    private static final String UUID4 = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final String EXT = "(pdf|png|jpg|webp|docx)";
    private static final Pattern RECEIPT = Pattern.compile(
            "^orgs/(" + OID + ")/payment-receipt/(" + OID + ")/(" + UUID4 + ")\\." + EXT + "$");
    private static final Pattern OTHER = Pattern.compile(
            "^orgs/(" + OID + ")/(expense-receipt|announcement|task-attachment|charge-act)/(" + UUID4 + ")\\." + EXT + "$");
    private static final Pattern BOARD_SCOPED = Pattern.compile(
            "^orgs/(" + OID + ")/boards/(" + OID + ")/(expense-receipt|announcement|task-attachment|charge-act)/("
                    + UUID4 + ")\\." + EXT + "$");
    private static final Pattern OBJECT_ID = Pattern.compile("^" + OID + "$");

    public static boolean isObjectId(String v) {
        return v != null && OBJECT_ID.matcher(v).matches();
    }

    /** Parsea una key; vacío si no cumple el formato (→ 400). */
    public static Optional<FileKey> parse(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_LENGTH) return Optional.empty();
        Matcher m = RECEIPT.matcher(key);
        if (m.matches()) {
            return Optional.of(new FileKey(m.group(1), FilePurpose.PAYMENT_RECEIPT, m.group(2), null, m.group(3), m.group(4)));
        }
        m = BOARD_SCOPED.matcher(key);
        if (m.matches()) {
            return Optional.of(new FileKey(m.group(1), FilePurpose.fromWire(m.group(3)).orElseThrow(), null,
                    m.group(2), m.group(4), m.group(5)));
        }
        m = OTHER.matcher(key);
        if (m.matches()) {
            return Optional.of(new FileKey(m.group(1), FilePurpose.fromWire(m.group(2)).orElseThrow(), null, null,
                    m.group(3), m.group(4)));
        }
        return Optional.empty();
    }

    /** Genera una key nueva (UUID v4 aleatorio) sin board (legada para propósitos de condominio). */
    public static FileKey generate(String orgId, FilePurpose purpose, String unitId, String ext) {
        return generate(orgId, purpose, unitId, null, ext);
    }

    /**
     * S8-02: con {@code boardId} (y propósito distinto de payment-receipt, que ya va por unidad) la key lleva el
     * prefijo del condominio y la lectura se autoriza contra ese board.
     */
    public static FileKey generate(String orgId, FilePurpose purpose, String unitId, String boardId, String ext) {
        if (!isObjectId(orgId)) throw new IllegalArgumentException("orgId");
        if (purpose == FilePurpose.PAYMENT_RECEIPT && !isObjectId(unitId)) throw new IllegalArgumentException("unitId");
        if (boardId != null && !isObjectId(boardId)) throw new IllegalArgumentException("boardId");
        boolean receipt = purpose == FilePurpose.PAYMENT_RECEIPT;
        return new FileKey(orgId, purpose, receipt ? unitId : null, receipt ? null : boardId,
                UUID.randomUUID().toString(), ext);
    }

    /** S8-02: ¿la key trae el board en su prefijo? */
    public boolean boardScoped() {
        return boardId != null;
    }

    public String value() {
        if (purpose == FilePurpose.PAYMENT_RECEIPT) {
            return PREFIX + orgId + "/" + purpose.wire() + "/" + unitId + "/" + uuid + "." + ext;
        }
        if (boardId != null) {
            return PREFIX + orgId + "/boards/" + boardId + "/" + purpose.wire() + "/" + uuid + "." + ext;
        }
        return PREFIX + orgId + "/" + purpose.wire() + "/" + uuid + "." + ext;
    }

    /** Prefijo que billing exige en {@code receiptFileId} (comprobante de pago de esa unidad). */
    public static String paymentReceiptPrefix(String orgId, String unitId) {
        return PREFIX + orgId + "/payment-receipt/" + unitId + "/";
    }
}
