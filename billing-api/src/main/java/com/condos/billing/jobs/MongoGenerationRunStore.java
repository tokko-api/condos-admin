package com.condos.billing.jobs;

import com.condos.billing.time.BusinessCalendar;
import org.bson.Document;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.Optional;

/** S2-06: {@link GenerationRunStore} en la colección {@code charge_generation_runs}. */
@Component
public class MongoGenerationRunStore implements GenerationRunStore {

    static final String COLLECTION = "charge_generation_runs";

    private final MongoTemplate mongo;
    private final BusinessCalendar calendar;

    public MongoGenerationRunStore(MongoTemplate mongo, BusinessCalendar calendar) {
        this.mongo = mongo;
        this.calendar = calendar;
    }

    private static Query byId(String boardId, String period) {
        return new Query(Criteria.where("_id").is(boardId + ":" + period));
    }

    @Override
    public Optional<Status> statusOf(String boardId, String period) {
        Document d = mongo.findOne(byId(boardId, period), Document.class, COLLECTION);
        return d == null || d.getString("status") == null ? Optional.empty() : Optional.of(Status.valueOf(d.getString("status")));
    }

    @Override
    public void markRunning(String orgId, String boardId, String period) {
        mongo.upsert(byId(boardId, period), new Update()
                .setOnInsert("created", calendar.now())
                .set("orgId", orgId).set("boardId", boardId).set("period", period)
                .set("status", Status.RUNNING.name()).set("startedAt", calendar.now())
                .unset("finishedAt").unset("error"), COLLECTION);
    }

    @Override
    public void markCompleted(String boardId, String period, int created) {
        mongo.findAndModify(byId(boardId, period), new Update()
                .set("status", Status.COMPLETED.name()).set("finishedAt", calendar.now())
                .set("chargesCreated", created).unset("error"),
                FindAndModifyOptions.options().upsert(true), Document.class, COLLECTION);
    }

    @Override
    public void markFailed(String boardId, String period, String error) {
        mongo.findAndModify(byId(boardId, period), new Update()
                .set("status", Status.FAILED.name()).set("finishedAt", calendar.now()).set("error", error),
                FindAndModifyOptions.options().upsert(true), Document.class, COLLECTION);
    }
}
