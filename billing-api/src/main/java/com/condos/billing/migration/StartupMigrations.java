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
 *   <li>Índices explícitos (auto-index-creation sigue apagado), incluido el único parcial de S2-06.</li>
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
        ensureRegularChargeUniqueIndex();
    }

    static final String UQ_REGULAR = "uq_regular_unit_schedule_period";
    static final String UQ_LEGACY = "uq_unit_schedule_period";

    /**
     * S2-06 / QA-B8: índice único anti-duplicado de cargos REGULARES (protege job y botón manual).
     * Si existe el viejo ({@code sparse}, sin partialFilterExpression) se reemplaza. Si hay duplicados,
     * la creación falla y el servicio no arranca: hay que depurar los duplicados (en prod la base está vacía, D3).
     */
    void ensureRegularChargeUniqueIndex() {
        var coll = mongo.getCollection("charges");
        boolean hasNew = false;
        for (Document ix : coll.listIndexes()) {
            String name = ix.getString("name");
            if (UQ_LEGACY.equals(name)) {
                coll.dropIndex(UQ_LEGACY);
                log.info("Migración S2-06: índice viejo {} (sparse) eliminado", UQ_LEGACY);
            } else if (UQ_REGULAR.equals(name)) {
                hasNew = true;
            }
        }
        if (hasNew) return;
        try {
            coll.createIndex(
                    new Document("unitId", 1).append("feeScheduleId", 1).append("period", 1),
                    new com.mongodb.client.model.IndexOptions().name(UQ_REGULAR).unique(true)
                            .partialFilterExpression(new Document("type", "REGULAR")));
            log.info("Migración S2-06: índice {} creado (unique, partial type=REGULAR)", UQ_REGULAR);
        } catch (com.mongodb.MongoException ex) {
            throw new IllegalStateException("No se pudo crear " + UQ_REGULAR + " (¿cargos REGULAR duplicados?). "
                    + "Elimina los duplicados de charges (unitId, feeScheduleId, period, type=REGULAR) antes de arrancar billing "
                    + "(en prod la base es nueva, D3).", ex);
        }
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
        charges.createIndex(new Index().named("ix_charge_org_board_status_due")
                .on("orgId", Sort.Direction.ASC).on("boardId", Sort.Direction.ASC)
                .on("status", Sort.Direction.ASC).on("dueDate", Sort.Direction.ASC));
        charges.createIndex(new Index().named("ix_charge_status_due")
                .on("status", Sort.Direction.ASC).on("dueDate", Sort.Direction.ASC));
        mongo.indexOps("payments").createIndex(new Index().named("ix_payment_org_board_recon")
                .on("orgId", Sort.Direction.ASC).on("boardId", Sort.Direction.ASC)
                .on("reconciliationStatus", Sort.Direction.ASC));
        // S3-05: estado de cuenta por unidad (agregación y paginación).
        charges.createIndex(new Index().named("ix_charge_org_unit_due")
                .on("orgId", Sort.Direction.ASC).on("unitId", Sort.Direction.ASC).on("dueDate", Sort.Direction.ASC));
        mongo.indexOps("payments").createIndex(new Index().named("ix_payment_org_unit_created")
                .on("orgId", Sort.Direction.ASC).on("unitId", Sort.Direction.ASC).on("createdAt", Sort.Direction.ASC));
        // S5-01 (S3-08): recaudado del mes y pagos por conciliar del resumen de cobranza.
        mongo.indexOps("payments").createIndex(new Index().named("ix_payment_org_recon_reconciledAt")
                .on("orgId", Sort.Direction.ASC).on("reconciliationStatus", Sort.Direction.ASC)
                .on("reconciledAt", Sort.Direction.ASC));
        // S11-06 (BE-11.6-1): reporte financiero por condominio y mes (ingresos del mes y acumulado).
        mongo.indexOps("payments").createIndex(new Index().named("ix_payment_org_board_recon_reconciledAt")
                .on("orgId", Sort.Direction.ASC).on("boardId", Sort.Direction.ASC)
                .on("reconciliationStatus", Sort.Direction.ASC).on("reconciledAt", Sort.Direction.ASC));
        mongo.indexOps("expenses").createIndex(new Index().named("ix_expense_org_board_status_period")
                .on("orgId", Sort.Direction.ASC).on("boardId", Sort.Direction.ASC)
                .on("status", Sort.Direction.ASC).on("period", Sort.Direction.ASC));
        // S3-01: corridas por cuota × periodo; consultas por board y periodo.
        mongo.indexOps("charge_generation_runs").createIndex(new Index().named("ix_run_board_period")
                .on("boardId", Sort.Direction.ASC).on("period", Sort.Direction.ASC));
    }
}
