package com.condos.billing.service;

import com.condos.billing.api.dto.CreateExtraordinaryChargeRequest;
import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;

import java.util.List;
import java.util.Optional;

public interface ChargeService {

    /**
     * Genera (si no existen ya) los cargos regulares del periodo para todas las unidades activas del board.
     * S3-01: registra una corrida MANUAL por cada cuota (aunque cree 0 cargos) con {@code triggeredBy}
     * = {@code sub} del JWT (lo pasa el controller; nunca sale del body). No aplica D7.
     */
    List<Charge> generateForPeriod(String orgId, String boardId, String period, String bearerToken, String triggeredBy);

    /** S3-01: falla a mitad de una generación; lleva cuántos cargos sí se crearon antes del error. */
    class PartialGenerationException extends RuntimeException {
        private final int created;
        public PartialGenerationException(int created, Throwable cause) {
            super("Generación interrumpida después de " + created + " cargos", cause);
            this.created = created;
        }
        public int created() { return created; }
    }

    /** S2-06: resultado de una generación: cargos creados y cuántos ya existían. */
    record GenerationOutcome(List<Charge> created, int alreadyExisting) {}

    /** S2-06: núcleo de generación con unidades ya resueltas (lo usan el botón manual y el job). */
    GenerationOutcome generateCharges(String orgId, String boardId, String period,
                                      List<com.condos.billing.model.FeeSchedule> schedules, List<String> unitIds);

    List<Charge> createExtraordinary(String orgId, CreateExtraordinaryChargeRequest req, String bearerToken);

    Optional<Charge> get(String id);

    Page<Charge> listByUnit(String orgId, String unitId, ChargeStatus status, int page, int size, String sortBy, Sort.Direction dir);

    Page<Charge> listByBoard(String orgId, String boardId, ChargeStatus status, int page, int size, String sortBy, Sort.Direction dir);
}
