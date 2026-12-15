package com.condos.billing.jobs;

import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.time.BusinessCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * S2-05 (ARQ-04 + CF-004, D1): marca OVERDUE los cargos PENDING/PARTIALLY_PAID cuyo vencimiento ya pasó
 * en hora de CDMX (vencen a partir de las 00:00 del día siguiente al {@code dueDayOfPeriod}, sin gracia).
 * <ul>
 *   <li>Diario a las 00:15 CDMX (cron configurable, zona explícita) y una corrida al arrancar para recuperar
 *       vencidos atrasados si el servicio estuvo caído.</li>
 *   <li>UN solo {@code updateMulti} con criterio de status explícito (nunca toca PAID ni CANCELLED) y
 *       {@code $inc version}: una conciliación con versión vieja no puede pisar el OVERDUE (reintenta).</li>
 *   <li>Idempotente y seguro con dos instancias a la vez. No expone endpoints. Logs solo con conteos.</li>
 * </ul>
 */
@Component
public class ChargeOverdueJob {

    private static final Logger log = LoggerFactory.getLogger(ChargeOverdueJob.class);
    static final List<String> OPEN_STATUSES = List.of(ChargeStatus.PENDING.name(), ChargeStatus.PARTIALLY_PAID.name());

    private final MongoTemplate mongo;
    private final BusinessCalendar calendar;

    public ChargeOverdueJob(MongoTemplate mongo, BusinessCalendar calendar) {
        this.mongo = mongo;
        this.calendar = calendar;
    }

    @Scheduled(cron = "${app.jobs.overdue.cron:0 15 0 * * *}", zone = "${app.business-zone:America/Mexico_City}")
    public void scheduled() {
        run("scheduled");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        run("startup");
    }

    /** Nunca propaga: un error no tumba el scheduler. @return cargos marcados (0 si falló). */
    public long run(String trigger) {
        long modified = 0;
        try {
            modified = markOverdue();
            log.info("ChargeOverdueJob ({}): {} cargos marcados OVERDUE", trigger, modified);
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            log.error("ChargeOverdueJob ({}) falló; cargos procesados: {}", trigger, modified);
        }
        return modified;
    }

    long markOverdue() {
        Instant startOfToday = calendar.startOfToday();
        Query q = new Query(Criteria.where("status").in(OPEN_STATUSES).and("dueDate").lt(startOfToday));
        Update u = new Update()
                .set("status", ChargeStatus.OVERDUE.name())
                .set("updatedAt", calendar.now())
                .inc("version", 1);
        return mongo.updateMulti(q, u, Charge.class).getModifiedCount();
    }
}
