package com.condos.billing.service;

import java.util.List;

/**
 * Cliente hacia board-api para resolver las unidades activas de una colonia
 * al generar cargos.
 *
 * LIMITACIÓN CONOCIDA: esta llamada usa el JWT del usuario que hizo la
 * petición original (se lo pasamos tal cual), NO un token de servicio. Eso
 * funciona mientras quien genera cargos tenga permiso para listar unidades
 * de ese board en board-api, pero no es la auth servicio-a-servicio "real"
 * que se documentó como pendiente en el diseño (la misma que falta en
 * condos-user-api -> condos-auth-api). Cuando se resuelva esa pieza de
 * infraestructura compartida, esta clase debe cambiar a usar un token de
 * servicio en vez de reenviar el del usuario.
 */
public interface BoardApiClient {
    /** S1-04: incluye boardId y orgId (board-api ya los expone en UnitResponse). */
    /**
     * S1-04: incluye boardId y orgId. S10-03 (ARQ-68): {@code residentUserIds} = personas con acceso (máx. 4); el
     * {@code residentUserId} (deprecado) es el primero. Para autorizar usar {@link #hasResident}.
     */
    record UnitRef(String id, String identifier, String residentUserId, String boardId, String orgId,
                   java.util.List<String> residentUserIds) {
        public UnitRef {
            residentUserIds = residentUserIds != null ? java.util.List.copyOf(residentUserIds)
                    : residentUserId != null ? java.util.List.of(residentUserId) : java.util.List.of();
        }

        public UnitRef(String id, String identifier, String residentUserId, String boardId, String orgId) {
            this(id, identifier, residentUserId, boardId, orgId, null);
        }

        /** ¿{@code userId} está entre las personas con acceso a la unidad? */
        public boolean hasResident(String userId) {
            return userId != null && residentUserIds.contains(userId);
        }
    }

    /** S1-04: referencia mínima de un board para validar pertenencia a la org. */
    record BoardRef(String id, String orgId, String supervisorUserId) {
        public BoardRef(String id, String orgId) { this(id, orgId, null); }
    }

    /** S6-01: board de la lista de la org con su supervisor asignado ({@code supervisorUserId}, puede ser null). */
    record BoardListRef(String id, String orgId, String supervisorUserId) {}

    List<UnitRef> listActiveUnitIds(String boardId, String bearerToken);

    /** Resuelve una unidad puntual (usado para validar ownership de un condomino). */
    UnitRef getUnit(String unitId, String bearerToken);

    /**
     * S1-04: resuelve un board en GET /boards/{id}. Devuelve null si board-api
     * responde 403/404; lanza excepción si board-api no responde (el llamador
     * debe negar: fail-closed).
     */
    BoardRef getBoard(String boardId, String bearerToken);

    /** S1-04: unidades del usuario del token (GET /units/mine). Lanza excepción si board-api falla. */
    List<UnitRef> listMyUnits(String bearerToken);

    /**
     * S6-01: todos los boards de la org (incluye archivados) vía GET /boards?orgId=…, con el token del usuario.
     * Lanza excepción si board-api falla (el llamador debe negar: fail-closed).
     */
    List<BoardListRef> listBoards(String orgId, String bearerToken);
}
