package com.condos.board.model;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Una casa/departamento dentro de una colonia (Board).
 * La facturación de cuotas (billing-api) se hace por unitId, no por boardId.
 */
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor @Builder
@Document("units")
@CompoundIndexes({
        @CompoundIndex(name = "uq_board_identifier", def = "{ 'boardId': 1, 'identifier': 1 }", unique = true)
})
public class Unit {
    @Id
    private String id;

    @Indexed
    private String boardId;    // colonia/condominio a la que pertenece

    @Indexed
    private String orgId;

    private String identifier;      // "Casa 12", "Depto 4B"
    private String ownerName;       // condómino/dueño, texto libre por ahora
    /**
     * S10-03 (ARQ-68): personas con acceso a la unidad (cuentas CONDOMINO de la org en user-api), máx. {@link #MAX_RESIDENTS},
     * sin duplicados, todas con los mismos permisos. Se escribe solo con operaciones atómicas de {@code UnitServiceImpl}.
     */
    @Indexed
    private List<String> residentUserIds;

    /**
     * @deprecated S10-03: espejo del primero de {@link #residentUserIds} (compatibilidad de lectura con documentos y
     * versiones previas, p. ej. durante un rollback). La migración {@code UnitResidentsMigration} copia este valor a la
     * lista al arrancar. No usarlo para autorizar: usar {@link #hasResident}.
     */
    @Deprecated
    private String residentUserId;
    private BigDecimal coefficient; // % de indiviso, opcional (prorrateo futuro de cuotas/voto)

    /**
     * ¿El residente de esta unidad es parte del comité de vigilancia de la
     * colonia? Solo tiene sentido si residentUserId no es null. Habilita, en
     * el frontend del condómino, las secciones de Aprobaciones y Actas.
     */
    @Builder.Default
    private boolean committeeMember = false;

    private UnitStatus status;

    private Instant createdAt;
    private Instant updatedAt;

    /** S10-03: tope de personas con acceso por unidad (decisión de Jorge, 2026-12-22). */
    public static final int MAX_RESIDENTS = 4;

    /**
     * S10-03: personas con acceso. Si el documento aún no tiene la lista (no migrado), se lee el campo viejo.
     * Nunca null; copia defensiva.
     */
    public List<String> residents() {
        if (residentUserIds != null) {
            return residentUserIds.stream().filter(Objects::nonNull).distinct().toList();
        }
        return residentUserId == null ? List.of() : List.of(residentUserId);
    }

    /** S10-03: ¿{@code userId} tiene acceso a esta unidad? (antes: "¿es <i>el</i> residente?"). */
    public boolean hasResident(String userId) {
        return userId != null && residents().contains(userId);
    }

    public static Unit newUnit(String orgId, String boardId, String identifier, String ownerName,
                                String residentUserId, BigDecimal coefficient) {
        return newUnit(orgId, boardId, identifier, ownerName, residentUserId, coefficient, false);
    }

    public static Unit newUnit(String orgId, String boardId, String identifier, String ownerName,
                                String residentUserId, BigDecimal coefficient, boolean committeeMember) {
        Instant now = Instant.now();
        return Unit.builder()
                .orgId(orgId)
                .boardId(boardId)
                .identifier(identifier)
                .ownerName(ownerName)
                .residentUserId(residentUserId)
                .residentUserIds(residentUserId == null ? new ArrayList<>() : new ArrayList<>(List.of(residentUserId)))
                .coefficient(coefficient)
                .committeeMember(committeeMember)
                .status(UnitStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }
}
