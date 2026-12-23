package com.condos.board.config;

import com.condos.board.model.Unit;
import com.mongodb.client.result.UpdateResult;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * S10-03 (ARQ-68): migración idempotente al arrancar board-api. Copia {@code units.residentUserId} (campo viejo, una
 * persona) a la lista {@code residentUserIds} cuando la lista no existe o no lo contiene (p. ej. un documento escrito
 * por una versión previa durante un rollback), sin pasar de 4. Correrla N veces deja el mismo resultado; un documento
 * sin residente no se toca. Si falla, board-api arranca igual (las lecturas aceptan el campo viejo) y se loguea.
 * Documentado en {@code deploy/GO-LIVE.md}.
 */
@Slf4j
@Component
public class UnitResidentsMigration implements ApplicationRunner {

    private final MongoTemplate mongo;

    public UnitResidentsMigration(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            long n = migrate();
            if (n > 0) log.info("S10-03: {} unidad(es) migradas a residentUserIds", n);
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
        }
    }

    /** @return documentos modificados en esta corrida (0 si ya estaba migrado). */
    public long migrate() {
        Document list = new Document("$ifNull", List.of("$residentUserIds", List.of()));
        Document filter = new Document("residentUserId", new Document("$type", "string"))
                .append("$expr", new Document("$and", List.of(
                        new Document("$not", List.of(new Document("$in", List.of("$residentUserId", list)))),
                        new Document("$lt", List.of(new Document("$size", list), Unit.MAX_RESIDENTS)))));
        List<Document> pipeline = List.of(new Document("$set", new Document("residentUserIds",
                new Document("$concatArrays", Arrays.asList(list, List.of("$residentUserId"))))));
        UpdateResult r = mongo.getCollection(mongo.getCollectionName(Unit.class)).updateMany(filter, pipeline);
        return r.getModifiedCount();
    }
}
