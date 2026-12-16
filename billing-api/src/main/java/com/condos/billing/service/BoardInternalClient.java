package com.condos.billing.service;

import java.util.List;

/**
 * S2-06 (A5): cliente de servicio hacia el endpoint interno de board-api
 * ({@code GET /internal/boards/{boardId}/units}, {@code X-Internal-Secret = INTERNAL_BOARD_SECRET}).
 * Separado de {@link BoardApiClient} (que reenvía el JWT del usuario). Sin datos personales.
 */
public interface BoardInternalClient {

    record UnitRef(String id, boolean active) {}

    record BoardUnits(String boardId, String orgId, boolean active, List<UnitRef> units) {}

    /** Lanza excepción si board-api no responde o responde error (el job registra el board como FAILED). */
    BoardUnits boardUnits(String boardId);
}
