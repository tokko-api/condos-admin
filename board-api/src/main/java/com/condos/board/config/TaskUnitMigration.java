package com.condos.board.config;

import com.condos.board.model.Task;
import com.condos.board.model.Unit;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * S11-03 (ARQ-70): migración idempotente al arrancar board-api. A cada incidencia SIN {@code unitId} que tenga quien la
 * reportó, le asigna la unidad de esa persona en ese condominio (misma org) cuando hay EXACTAMENTE una. Si no tiene
 * unidad ahí (ya salió, o es personal) o tiene varias, se queda sin unidad y la ve solo el personal (fail-closed).
 * Correrla N veces deja el mismo resultado (solo toca documentos sin unitId). Si falla, board-api arranca igual y se
 * loguea. Documentado en {@code deploy/GO-LIVE.md}.
 */
@Slf4j
@Component
public class TaskUnitMigration implements ApplicationRunner {

    private final MongoTemplate mongo;

    public TaskUnitMigration(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            long n = migrate();
            if (n > 0) log.info("S11-03: {} incidencia(s) con unidad resuelta por quien la reportó", n);
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
        }
    }

    /** @return documentos modificados en esta corrida (0 si ya estaba migrado). */
    public long migrate() {
        var tasks = mongo.getCollection(mongo.getCollectionName(Task.class));
        var units = mongo.getCollection(mongo.getCollectionName(Unit.class));
        Document pending = new Document("unitId", null).append("reportedBy", new Document("$type", "string"));
        Map<String, String> cache = new HashMap<>(); // orgId|boardId|reportedBy -> unitId ("" = sin unidad única)
        long modified = 0;
        for (Document t : tasks.find(pending).projection(new Document("orgId", 1).append("boardId", 1).append("reportedBy", 1))) {
            String org = t.getString("orgId"), board = t.getString("boardId"), who = t.getString("reportedBy");
            if (org == null || board == null) continue;
            String unitId = cache.computeIfAbsent(org + "|" + board + "|" + who, k -> {
                // misma regla que UnitRepository.findByResidentUserId (lista S10-03 o el campo viejo sin lista)
                Document who4 = new Document("$or", List.of(new Document("residentUserIds", who),
                        new Document("residentUserId", who).append("residentUserIds", new Document("$exists", false))));
                List<Document> found = units.find(new Document("orgId", org).append("boardId", board).append("$and", List.of(who4))).projection(new Document("_id", 1)).limit(2).into(new java.util.ArrayList<>());
                return found.size() == 1 ? String.valueOf(found.get(0).get("_id")) : "";
            });
            if (unitId.isEmpty()) continue;
            modified += tasks.updateOne(new Document("_id", t.get("_id")).append("unitId", null),
                    new Document("$set", new Document("unitId", unitId))).getModifiedCount();
        }
        return modified;
    }
}
