package com.condos.billing.it;

import com.condos.billing.migration.StartupMigrations;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.service.ChargeService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S2-06 con Mongo real: índice parcial (QA-S2-06i/j, QA-13) y job + botón concurrentes (QA-S2-06f). */
class ChargeGenerationIT extends AbstractMongoIT {

    @Autowired MongoTemplate mongo;
    @Autowired StartupMigrations migrations;
    @Autowired ChargeService chargeService;
    @Autowired ChargeRepository charges;
    @Autowired com.condos.billing.jobs.GenerationRunStore runs;

    @BeforeEach
    void clean() {
        mongo.getDb().getCollection("charges").deleteMany(new Document());
        mongo.getDb().getCollection("charge_generation_runs").deleteMany(new Document());
    }

    private Document regularIndex() {
        for (Document ix : mongo.getCollection("charges").listIndexes()) {
            if ("uq_regular_unit_schedule_period".equals(ix.getString("name"))) return ix;
        }
        return null;
    }

    @Test
    void partialUniqueIndexExistsAndRestartIsNoop() {
        Document ix = regularIndex();
        assertThat(ix).isNotNull();
        assertThat(ix.getBoolean("unique")).isTrue();
        assertThat(ix.get("partialFilterExpression", Document.class)).isEqualTo(new Document("type", "REGULAR"));
        migrations.run();
        migrations.run();
        assertThat(regularIndex()).isEqualTo(ix);
    }

    @Test
    void legacySparseIndexIsReplaced() {
        mongo.getCollection("charges").dropIndex("uq_regular_unit_schedule_period");
        mongo.getCollection("charges").createIndex(
                new Document("unitId", 1).append("feeScheduleId", 1).append("period", 1),
                new com.mongodb.client.model.IndexOptions().name("uq_unit_schedule_period").unique(true).sparse(true));
        migrations.run();
        List<String> names = new ArrayList<>();
        mongo.getCollection("charges").listIndexes().forEach(d -> names.add(d.getString("name")));
        assertThat(names).contains("uq_regular_unit_schedule_period").doesNotContain("uq_unit_schedule_period");
    }

    /** QA-13 / QA-S2-06j: dos extraordinarias de la misma unidad y periodo → ambas se guardan. */
    @Test
    void extraordinaryChargesAreNotConstrained() {
        for (int i = 0; i < 2; i++) {
            charges.save(Charge.newCharge("org", "b", "u1", null, ChargeType.EXTRAORDINARY, "Pintura",
                    new BigDecimal("100.00"), "2027-02", Instant.now(), null, Instant.now()));
        }
        assertThat(charges.count()).isEqualTo(2);
    }

    @Test
    void duplicateRegularIsRejectedByIndex() {
        var c = Charge.newCharge("org", "b", "u1", "fs", ChargeType.REGULAR, "x", new BigDecimal("1.00"), "2027-02",
                Instant.now(), null, Instant.now());
        charges.save(c);
        var dup = Charge.newCharge("org", "b", "u1", "fs", ChargeType.REGULAR, "x", new BigDecimal("1.00"), "2027-02",
                Instant.now(), null, Instant.now());
        assertThatThrownBy(() -> charges.save(dup)).isInstanceOf(DuplicateKeyException.class);
    }

    /** QA-S2-06f: job y botón manual en paralelo → 1 cargo por unidad×cuota×periodo. */
    @Test
    void concurrentGenerationsDoNotDuplicate() throws Exception {
        FeeSchedule s = FeeSchedule.newSchedule("org", "b", "Mant", new BigDecimal("500.00"), "MXN",
                FeeFrequency.MONTHLY, 10, "adm", Instant.now());
        s.setId("fs-1");
        List<String> units = List.of("u1", "u2", "u3");
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> { barrier.await(); return chargeService.generateCharges("org", "b", "2027-02", List.of(s), units); });
            var f2 = pool.submit(() -> { barrier.await(); return chargeService.generateCharges("org", "b", "2027-02", List.of(s), units); });
            var r1 = f1.get(10, TimeUnit.SECONDS);
            var r2 = f2.get(10, TimeUnit.SECONDS);
            assertThat(r1.created().size() + r2.created().size()).isEqualTo(3);
            assertThat(r1.alreadyExisting() + r2.alreadyExisting()).isEqualTo(3);
        } finally {
            pool.shutdownNow();
        }
        for (String u : units) {
            assertThat(mongo.getCollection("charges").countDocuments(
                    new Document("unitId", u).append("feeScheduleId", "fs-1").append("period", "2027-02"))).isEqualTo(1);
        }
    }

    // ---------------------------------------------------------------- S3-01

    /** S3-01: corrida por cuota × periodo, attempts con origen y sub; markRunning nunca degrada un COMPLETED. */
    @Test
    void runStoreRecordsAttemptsPerSchedule() {
        var M = com.condos.billing.jobs.GenerationRunStore.Source.MANUAL;
        var R = com.condos.billing.jobs.GenerationRunStore.Source.RECOVERY;
        runs.markRunning("org", "b", "fs-1", "2027-01", M);
        runs.markCompleted("org", "b", "fs-1", "2027-01", M, "admin-sub", 3);
        runs.markRunning("org", "b", "fs-1", "2027-01", R);
        assertThat(runs.statusOf("fs-1", "2027-01")).contains(com.condos.billing.jobs.GenerationRunStore.Status.COMPLETED);
        assertThat(runs.statusOf("fs-2", "2027-01")).isEmpty();

        Document d = mongo.getCollection("charge_generation_runs").find(new Document("_id", "fs-1:2027-01")).first();
        assertThat(d).isNotNull();
        assertThat(d.getString("boardId")).isEqualTo("b");
        assertThat(d.getString("lastSource")).isEqualTo("MANUAL");
        List<Document> attempts = d.getList("attempts", Document.class);
        assertThat(attempts).singleElement().satisfies(a -> {
            assertThat(a.getString("triggeredBy")).isEqualTo("admin-sub");
            assertThat(a.getInteger("created")).isEqualTo(3);
        });
        for (int i = 0; i < 25; i++) runs.markCompleted("org", "b", "fs-1", "2027-01", M, "admin-sub", 0);
        d = mongo.getCollection("charge_generation_runs").find(new Document("_id", "fs-1:2027-01")).first();
        assertThat(d.getList("attempts", Document.class)).hasSize(20);
        boolean hasIndex = false;
        for (Document ix : mongo.getCollection("charge_generation_runs").listIndexes()) {
            if ("ix_run_board_period".equals(ix.getString("name"))) hasIndex = true;
        }
        assertThat(hasIndex).isTrue();
    }

    /** QA-S3-01j: manual y recuperación concurrentes → 1 cargo por unidad y las dos corridas registradas. */
    @Test
    void concurrentManualAndRecoveryAreBothRecorded() throws Exception {
        FeeSchedule s = FeeSchedule.newSchedule("org", "b", "Mant", new BigDecimal("500.00"), "MXN",
                FeeFrequency.MONTHLY, 10, "adm", Instant.now());
        s.setId("fs-c");
        List<String> units = List.of("u1", "u2", "u3", "u4");
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var sources = List.of(com.condos.billing.jobs.GenerationRunStore.Source.MANUAL,
                    com.condos.billing.jobs.GenerationRunStore.Source.RECOVERY);
            var futures = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (var src : sources) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    runs.markRunning("org", "b", "fs-c", "2027-02", src);
                    var out = chargeService.generateCharges("org", "b", "2027-02", List.of(s), units);
                    runs.markCompleted("org", "b", "fs-c", "2027-02", src, "x", out.created().size());
                    return out.created().size();
                }));
            }
            int total = 0;
            for (var f : futures) total += f.get(10, TimeUnit.SECONDS);
            assertThat(total).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
        Document d = mongo.getCollection("charge_generation_runs").find(new Document("_id", "fs-c:2027-02")).first();
        assertThat(d.getList("attempts", Document.class)).hasSize(2);
        assertThat(d.getString("status")).isEqualTo("COMPLETED");
        assertThat(mongo.getCollection("charges").countDocuments(new Document("feeScheduleId", "fs-c"))).isEqualTo(4);
    }
}
