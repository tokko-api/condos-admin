package com.condos.auth.service;

import java.util.Set;

/**
 * S10-01 (ARQ-63): resuelve en board-api, con el token del propio SUPERVISOR (mismo mecanismo que user-api en S7-05),
 * los condóminos con acceso a alguna unidad de los condominios que supervisa.
 */
public interface BoardScopeClient {

    /**
     * ids de usuario con acceso ({@code residentUserIds}, S10-03) a las unidades (activas o no) de los boards de
     * {@code orgId} cuyo {@code supervisorUserId} es {@code supervisorId}. Si board-api no responde → 503 (fail-closed).
     */
    Set<String> residentUserIdsOfSupervisedBoards(String orgId, String supervisorId, String bearerToken);
}
