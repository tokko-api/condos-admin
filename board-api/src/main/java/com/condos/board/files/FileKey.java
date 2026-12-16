package com.condos.board.files;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S2-04 (SEC-04): key de objeto GENERADA POR EL SERVIDOR.
 * <ul>
 *   <li>{@code orgs/{orgId}/payment-receipt/{unitId}/{uuidv4}.{ext}}</li>
 *   <li>{@code orgs/{orgId}/{purpose}/{uuidv4}.{ext}} para los demás propósitos</li>
 * </ul>
 * La regex está anclada y se evalúa ANTES de tocar el almacenamiento: rechaza por construcción
 * {@code ..}, {@code %2e}, {@code //}, {@code \}, mayúsculas y longitudes mayores a {@value #MAX_LENGTH}.
 */
public record FileKey(String orgId, FilePurpose purpose, String unitId, String uuid, String ext) {

    public static final int MAX_LENGTH = 512;
    public static final String PREFIX = "orgs/";

    private static final String OID = "[0-9a-f]{24}";
    private static final String UUID4 = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private static final String EXT = "(pdf|png|jpg|webp|docx)";
    private static final Pattern RECEIPT = Pattern.compile(
            "^orgs/(" + OID + ")/payment-receipt/(" + OID + ")/(" + UUID4 + ")\\." + EXT + "$");
    private static final Pattern OTHER = Pattern.compile(
            "^orgs/(" + OID + ")/(expense-receipt|announcement|task-attachment|charge-act)/(" + UUID4 + ")\\." + EXT + "$");
    private static final Pattern OBJECT_ID = Pattern.compile("^" + OID + "$");

    public static boolean isObjectId(String v) {
        return v != null && OBJECT_ID.matcher(v).matches();
    }

    /** Parsea una key; vacío si no cumple el formato (→ 400). */
    public static Optional<FileKey> parse(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_LENGTH) return Optional.empty();
        Matcher m = RECEIPT.matcher(key);
        if (m.matches()) {
            return Optional.of(new FileKey(m.group(1), FilePurpose.PAYMENT_RECEIPT, m.group(2), m.group(3), m.group(4)));
        }
        m = OTHER.matcher(key);
        if (m.matches()) {
            return Optional.of(new FileKey(m.group(1), FilePurpose.fromWire(m.group(2)).orElseThrow(), null,
                    m.group(3), m.group(4)));
        }
        return Optional.empty();
    }

    /** Genera una key nueva (UUID v4 aleatorio). */
    public static FileKey generate(String orgId, FilePurpose purpose, String unitId, String ext) {
        if (!isObjectId(orgId)) throw new IllegalArgumentException("orgId");
        if (purpose == FilePurpose.PAYMENT_RECEIPT && !isObjectId(unitId)) throw new IllegalArgumentException("unitId");
        return new FileKey(orgId, purpose, purpose == FilePurpose.PAYMENT_RECEIPT ? unitId : null,
                UUID.randomUUID().toString(), ext);
    }

    public String value() {
        return purpose == FilePurpose.PAYMENT_RECEIPT
                ? PREFIX + orgId + "/" + purpose.wire() + "/" + unitId + "/" + uuid + "." + ext
                : PREFIX + orgId + "/" + purpose.wire() + "/" + uuid + "." + ext;
    }

    /** Prefijo que billing exige en {@code receiptFileId} (comprobante de pago de esa unidad). */
    public static String paymentReceiptPrefix(String orgId, String unitId) {
        return PREFIX + orgId + "/payment-receipt/" + unitId + "/";
    }
}
