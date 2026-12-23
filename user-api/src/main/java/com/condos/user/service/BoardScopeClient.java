package com.condos.user.service;

import java.util.Set;

/**
 * S7-05 (S7-REV-03 / ARQ-39c): resuelve en board-api, con el token del propio SUPERVISOR (el mismo mecanismo que
 * billing-api), los condóminos con unidad en los condominios que supervisa.
 */
public interface BoardScopeClient {

    /**
     * ids de usuario con acceso ({@code residentUserIds}, S10-03) a las unidades (activas o no) de los boards de {@code orgId} cuyo
     * {@code supervisorUserId} es {@code supervisorId}. Si board-api no responde → 503 (fail-closed).
     */
    Set<String> residentUserIdsOfSupervisedBoards(String orgId, String supervisorId, String bearerToken);
}
