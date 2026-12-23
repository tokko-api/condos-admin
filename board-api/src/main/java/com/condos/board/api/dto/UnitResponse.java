package com.condos.board.api.dto;

import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;

import java.math.BigDecimal;
import java.time.Instant;

public record UnitResponse(
        String id,
        String boardId,
        String orgId,
        String identifier,
        String ownerName,
        String residentUserId,                 // deprecado (S10-03): el primero de residentUserIds, para clientes previos
        java.util.List<String> residentUserIds, // S10-03 (ARQ-68): personas con acceso (máx. 4)
        BigDecimal coefficient,
        boolean committeeMember,
        UnitStatus status,
        Instant createdAt,
        Instant updatedAt
) {
    public static UnitResponse from(Unit u) {
        return new UnitResponse(
                u.getId(), u.getBoardId(), u.getOrgId(), u.getIdentifier(),
                u.getOwnerName(), u.residents().isEmpty() ? null : u.residents().get(0), u.residents(), u.getCoefficient(),
                u.isCommitteeMember(), u.getStatus(), u.getCreatedAt(), u.getUpdatedAt()
        );
    }
}
