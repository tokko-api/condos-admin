package com.condos.board.payment;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * S3-04: vista de datos de pago. Sin configurar → solo {@code configured:false}.
 * Staff: sin {@code references}; con {@code lastChange} si la CLABE o el titular cambiaron en los últimos 7 días.
 * Condómino: con {@code references} de SUS unidades activas en el board; nunca el autor del cambio.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentInfoResponse(
        boolean configured,
        String bankName,
        String accountHolder,
        String clabe,
        String instructions,
        Instant updatedAt,
        LastChange lastChange,
        List<UnitReference> references
) {
    public record LastChange(Instant at, String byName, String last4) {}

    public record UnitReference(String unitId, String identifier, String reference) {}

    public static PaymentInfoResponse notConfigured() {
        return new PaymentInfoResponse(false, null, null, null, null, null, null, null);
    }
}
