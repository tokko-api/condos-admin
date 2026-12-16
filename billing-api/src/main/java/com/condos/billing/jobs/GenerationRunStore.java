package com.condos.billing.jobs;

import java.util.Optional;

/**
 * S2-06: control de corrida por board y periodo ({@code charge_generation_runs},
 * {@code _id = "<boardId>:<period>"}). El job solo genera los boards SIN COMPLETED en el periodo actual,
 * lo que resuelve el reinicio a mitad y la recuperación.
 */
public interface GenerationRunStore {

    enum Status { RUNNING, COMPLETED, FAILED }

    Optional<Status> statusOf(String boardId, String period);

    void markRunning(String orgId, String boardId, String period);

    void markCompleted(String boardId, String period, int created);

    void markFailed(String boardId, String period, String error);
}
