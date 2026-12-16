package com.condos.billing.jobs;

import java.util.Optional;

/**
 * Control de corridas de generación ({@code charge_generation_runs}).
 * <p>
 * S3-01 (ARQ-15/D7, decisión QA-S3-01h): la granularidad es <b>cuota × periodo</b>
 * ({@code _id = "<feeScheduleId>:<period>"}), no board × periodo: una cuota nueva no queda bloqueada por
 * una corrida COMPLETED anterior del mismo board. Cada intento (job o botón manual) se agrega a
 * {@code attempts} (últimos 20) con su origen y quién lo disparó ({@code sub} del JWT o {@code "system"}).
 * Los documentos viejos {@code boardId:period} se ignoran.
 */
public interface GenerationRunStore {

    enum Status { RUNNING, COMPLETED, FAILED }

    /** Origen de la corrida. */
    enum Source { SCHEDULED, RECOVERY, MANUAL }

    /** Quién dispara las corridas automáticas. */
    String SYSTEM = "system";

    Optional<Status> statusOf(String feeScheduleId, String period);

    /** Marca RUNNING salvo que ya esté COMPLETED (nunca degrada una corrida terminada). */
    void markRunning(String orgId, String boardId, String feeScheduleId, String period, Source source);

    void markCompleted(String orgId, String boardId, String feeScheduleId, String period,
                       Source source, String triggeredBy, int created);

    void markFailed(String orgId, String boardId, String feeScheduleId, String period,
                    Source source, String triggeredBy, int created, String error);
}
