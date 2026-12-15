package com.condos.billing.jobs;

import com.condos.billing.model.FeeFrequency;
import com.condos.billing.model.FeeSchedule;
import com.condos.billing.repository.FeeScheduleRepository;
import com.condos.billing.service.BoardInternalClient;
import com.condos.billing.service.ChargeService;
import com.condos.billing.time.BusinessCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * S2-06 (CF-003, D1): generación automática de cargos MENSUALES del periodo actual (CDMX).
 * <ul>
 *   <li>Día 1 a las 00:05 CDMX; recuperación al arrancar y diaria a las 00:20 CDMX (solo boards con el
 *       periodo actual pendiente o FAILED). Nunca genera periodos futuros.</li>
 *   <li>Boards = cuotas activas MONTHLY agrupadas por (orgId, boardId). Otras frecuencias → warn y se
 *       omiten (QA-B9).</li>
 *   <li>Unidades por el endpoint interno de board-api. Si el orgId del board ≠ orgId de la cuota → el
 *       board se omite (FAILED) y se registra.</li>
 *   <li>Catch por board (un board caído no detiene a los demás) y resumen en INFO.</li>
 * </ul>
 * Unidades dadas de alta a mitad de mes no se cobran solas (el periodo ya quedó COMPLETED): botón manual.
 */
@Component
public class ChargeGenerationJob {

    private static final Logger log = LoggerFactory.getLogger(ChargeGenerationJob.class);

    public record Summary(String period, int boardsOk, int boardsFailed, int boardsSkipped, int chargesCreated) {}

    private final FeeScheduleRepository schedules;
    private final BoardInternalClient boards;
    private final ChargeService charges;
    private final GenerationRunStore runs;
    private final BusinessCalendar calendar;

    public ChargeGenerationJob(FeeScheduleRepository schedules, BoardInternalClient boards, ChargeService charges,
                               GenerationRunStore runs, BusinessCalendar calendar) {
        this.schedules = schedules;
        this.boards = boards;
        this.charges = charges;
        this.runs = runs;
        this.calendar = calendar;
    }

    @Scheduled(cron = "${app.jobs.generation.cron:0 5 0 1 * *}", zone = "${app.business-zone:America/Mexico_City}")
    public void monthly() {
        runSafely("monthly");
    }

    @Scheduled(cron = "${app.jobs.generation.recovery-cron:0 20 0 * * *}", zone = "${app.business-zone:America/Mexico_City}")
    public void dailyRecovery() {
        runSafely("recovery");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        runSafely("startup");
    }

    Summary runSafely(String trigger) {
        try {
            return run(trigger);
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            return new Summary(calendar.currentPeriod().toString(), 0, 0, 0, 0);
        }
    }

    public Summary run(String trigger) {
        String period = calendar.currentPeriod().toString(); // nunca un periodo futuro
        List<FeeSchedule> active = schedules.findByActiveTrue();

        Map<String, List<FeeSchedule>> byBoard = new LinkedHashMap<>();
        for (FeeSchedule s : active) {
            if (s.getFrequency() != FeeFrequency.MONTHLY) {
                log.warn("ChargeGenerationJob: cuota {} con frecuencia {} omitida (solo MONTHLY se genera sola)",
                        s.getId(), s.getFrequency());
                continue;
            }
            byBoard.computeIfAbsent(s.getOrgId() + "|" + s.getBoardId(), k -> new ArrayList<>()).add(s);
        }

        int ok = 0, failed = 0, skipped = 0, created = 0;
        for (var entry : byBoard.entrySet()) {
            List<FeeSchedule> boardSchedules = entry.getValue();
            String orgId = boardSchedules.get(0).getOrgId();
            String boardId = boardSchedules.get(0).getBoardId();

            if (runs.statusOf(boardId, period).filter(s -> s == GenerationRunStore.Status.COMPLETED).isPresent()) {
                skipped++;
                continue;
            }
            try {
                runs.markRunning(orgId, boardId, period);
                var resolved = boards.boardUnits(boardId);
                if (resolved == null || !Objects.equals(orgId, resolved.orgId())) {
                    log.error("ChargeGenerationJob: boardId={} omitido: el orgId del board no coincide con el de la cuota", boardId);
                    runs.markFailed(boardId, period, "org mismatch");
                    failed++;
                    continue;
                }
                if (!resolved.active()) {
                    runs.markCompleted(boardId, period, 0);
                    skipped++;
                    continue;
                }
                List<String> unitIds = resolved.units() == null ? List.of() : resolved.units().stream()
                        .filter(BoardInternalClient.UnitRef::active).map(BoardInternalClient.UnitRef::id)
                        .collect(Collectors.toList());
                var outcome = charges.generateCharges(orgId, boardId, period, boardSchedules, unitIds);
                runs.markCompleted(boardId, period, outcome.created().size());
                created += outcome.created().size();
                ok++;
            } catch (Exception ex) {
                log.error("ChargeGenerationJob: falló boardId={} periodo={}", boardId, period, ex);
                try {
                    runs.markFailed(boardId, period, ex.getClass().getSimpleName());
                } catch (Exception inner) {
                    log.error("Unhandled exception", inner);
                }
                failed++;
            }
        }
        var summary = new Summary(period, ok, failed, skipped, created);
        log.info("ChargeGenerationJob ({}): periodo={} boards OK={} con error={} omitidos={} cargos creados={}",
                trigger, period, ok, failed, skipped, created);
        return summary;
    }
}
