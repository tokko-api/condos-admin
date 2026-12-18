package com.condos.billing.jobs;

import com.condos.billing.time.BusinessCalendar;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * {@link GenerationRunStore} en la colección {@code charge_generation_runs} (S2-06; S3-01: por cuota × periodo,
 * con {@code lastSource} y {@code attempts} acotado a 20 con {@code $push/$slice}). Upserts atómicos: dos
 * corridas concurrentes (job + botón) quedan las dos registradas sin perder intentos.
 */
@Component
public class MongoGenerationRunStore implements GenerationRunStore {

    static final String COLLECTION = "charge_generation_runs";
    static final int MAX_ATTEMPTS = 20;

    private final MongoTemplate mongo;
    private final BusinessCalendar calendar;

    public MongoGenerationRunStore(MongoTemplate mongo, BusinessCalendar calendar) {
        this.mongo = mongo;
        this.calendar = calendar;
    }

    static String id(String feeScheduleId, String period) {
        return feeScheduleId + ":" + period;
    }

    private static Query byId(String feeScheduleId, String period) {
        return new Query(Criteria.where("_id").is(id(feeScheduleId, period)));
    }

    @Override
    public Optional<Status> statusOf(String feeScheduleId, String period) {
        Document d = mongo.findOne(byId(feeScheduleId, period), Document.class, COLLECTION);
        return d == null || d.getString("status") == null ? Optional.empty() : Optional.of(Status.valueOf(d.getString("status")));
    }

    @Override
    public void markRunning(String orgId, String boardId, String feeScheduleId, String period, Source source) {
        Query notCompleted = new Query(Criteria.where("_id").is(id(feeScheduleId, period))
                .and("status").ne(Status.COMPLETED.name()));
        var res = mongo.updateFirst(notCompleted, new Update()
                .set("status", Status.RUNNING.name()).set("startedAt", calendar.now()).set("lastSource", source.name()), COLLECTION);
        if (res.getMatchedCount() == 0) {
            try {
                // No existe (o está COMPLETED): solo inserta si no existe; nunca toca un COMPLETED.
                mongo.upsert(byId(feeScheduleId, period), base(new Update(), orgId, boardId, feeScheduleId, period)
                        .setOnInsert("status", Status.RUNNING.name())
                        .setOnInsert("startedAt", calendar.now())
                        .setOnInsert("lastSource", source.name()), COLLECTION);
            } catch (DuplicateKeyException race) {
                // otra corrida lo insertó al mismo tiempo: no es un error
            }
        }
    }

    @Override
    public void markCompleted(String orgId, String boardId, String feeScheduleId, String period,
                              Source source, String triggeredBy, int created) {
        finish(orgId, boardId, feeScheduleId, period, source, triggeredBy, created, Status.COMPLETED, null);
    }

    @Override
    public void markFailed(String orgId, String boardId, String feeScheduleId, String period,
                           Source source, String triggeredBy, int created, String error) {
        finish(orgId, boardId, feeScheduleId, period, source, triggeredBy, created, Status.FAILED, error);
    }

    private void finish(String orgId, String boardId, String feeScheduleId, String period, Source source,
                        String triggeredBy, int created, Status status, String error) {
        var now = calendar.now();
        Document attempt = new Document("source", source.name())
                .append("triggeredBy", triggeredBy)
                .append("at", java.util.Date.from(now))
                .append("created", created)
                .append("status", status.name());
        if (error != null) attempt.append("error", error);
        Update u = base(new Update(), orgId, boardId, feeScheduleId, period)
                .set("status", status.name())
                .set("lastSource", source.name())
                .set("finishedAt", now)
                .push("attempts").slice(-MAX_ATTEMPTS).each(attempt);
        if (error == null) u.unset("error"); else u.set("error", error);
        try {
            mongo.upsert(byId(feeScheduleId, period), u, COLLECTION);
        } catch (DuplicateKeyException race) {
            mongo.upsert(byId(feeScheduleId, period), u, COLLECTION); // el otro ya insertó: ahora es update
        }
    }

    private static Update base(Update u, String orgId, String boardId, String feeScheduleId, String period) {
        return u.set("orgId", orgId).set("boardId", boardId).set("feeScheduleId", feeScheduleId).set("period", period);
    }
}
