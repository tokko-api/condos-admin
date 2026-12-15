package com.condos.billing.migration;

import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

/**
 * S2-03 (A6): migraciones de billing al arrancar, ADITIVAS e IDEMPOTENTES, durante la creación del
 * contexto (antes de que Tomcat abra el puerto: el healthcheck no da verde mientras migra). Si fallan,
 * el servicio no arranca.
 * <ul>
 *   <li>{@code version = 0} donde falte en {@code charges} y {@code unit_credits} (con {@code @Version}, un
 *       documento sin versión se insertaría como nuevo). Si se hace rollback a una versión que borre el
 *       campo, el siguiente arranque lo vuelve a poner.</li>
 *   <li>{@code allocations = []} donde falte en {@code charges}.</li>
 *   <li>Índices explícitos (auto-index-creation sigue apagado).</li>
 * </ul>
 */
@Component
public class StartupMigrations implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(StartupMigrations.class);

    private final MongoTemplate mongo;

    public StartupMigrations(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void afterSingletonsInstantiated() {
        try {
            run();
        } catch (RuntimeException ex) {
            log.error("Unhandled exception", ex);
            throw new IllegalStateException("Falló la migración de arranque de billing-api", ex);
        }
    }

    public void run() {
        initVersion("charges");
        initVersion("unit_credits");
        UpdateResult alloc = mongo.getCollection("charges").updateMany(
                new Document("allocations", new Document("$exists", false)),
                new Document("$set", new Document("allocations", new java.util.ArrayList<>())));
        if (alloc.getModifiedCount() > 0) {
            log.info("Migración S2-03: allocations=[] en {} cargos", alloc.getModifiedCount());
        }
        ensureIndexes();
    }

    private void initVersion(String collection) {
        UpdateResult r = mongo.updateMulti(new Query(Criteria.where("version").exists(false)),
                new Update().set("version", 0L), collection);
        if (r.getModifiedCount() > 0) {
            log.info("Migración S2-03: version=0 en {} documentos de {}", r.getModifiedCount(), collection);
        }
    }

    private void ensureIndexes() {
        var charges = mongo.indexOps("charges");
        charges.ensureIndex(new Index().named("ix_charge_org_board_status_due")
                .on("orgId", Sort.Direction.ASC).on("boardId", Sort.Direction.ASC)
                .on("status", Sort.Direction.ASC).on("dueDate", Sort.Direction.ASC));
        charges.ensureIndex(new Index().named("ix_charge_status_due")
                .on("status", Sort.Direction.ASC).on("dueDate", Sort.Direction.ASC));
        mongo.indexOps("payments").ensureIndex(new Index().named("ix_payment_org_board_recon")
                .on("orgId", Sort.Direction.ASC).on("boardId", Sort.Direction.ASC)
                .on("reconciliationStatus", Sort.Direction.ASC));
    }
}
