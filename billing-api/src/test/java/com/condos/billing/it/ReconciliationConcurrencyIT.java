package com.condos.billing.it;

import com.condos.billing.migration.StartupMigrations;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.repository.UnitCreditRepository;
import com.condos.billing.service.CreditService;
import com.condos.billing.service.PaymentService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * S2-03 (ARQ-01) con Mongo real (replica set + transacciones):
 * QA-S2-03d/e/f/h/i y QA-05. Mutación esperada (QA-S2-03k): quitar @Version de Charge o UnitCredit,
 * o la llave paymentId, pone en rojo estos tests.
 */
class ReconciliationConcurrencyIT extends AbstractMongoIT {

    @Autowired PaymentService payments;
    @Autowired PaymentRepository paymentRepo;
    @Autowired ChargeRepository chargeRepo;
    @Autowired UnitCreditRepository creditRepo;
    @Autowired MongoTemplate mongo;
    @Autowired StartupMigrations migrations;
    @MockitoSpyBean CreditService credits;

    @BeforeEach
    void clean() {
        mongo.getDb().getCollection("charges").deleteMany(new Document());
        mongo.getDb().getCollection("payments").deleteMany(new Document());
        mongo.getDb().getCollection("unit_credits").deleteMany(new Document());
    }

    private Charge charge(String amount, String due) {
        return chargeRepo.save(Charge.newCharge("org", "b1", "u1", "fs", ChargeType.EXTRAORDINARY, "Cuota",
                new BigDecimal(amount), null, Instant.parse(due), null, Instant.now()));
    }

    private Payment payment(String amount, List<String> chargeIds) {
        return paymentRepo.save(Payment.newPayment("org", "b1", "u1", chargeIds, new BigDecimal(amount),
                PaymentMethod.TRANSFER, null, Instant.now()));
    }

    private List<String> runConcurrently(List<String> paymentIds) throws Exception {
        var barrier = new CyclicBarrier(paymentIds.size());
        var pool = Executors.newFixedThreadPool(paymentIds.size());
        try {
            List<Future<String>> fs = new ArrayList<>();
            for (String id : paymentIds) {
                fs.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        payments.reconcile(id, true, "admin");
                        return "OK";
                    } catch (ResponseStatusException e) {
                        return String.valueOf(e.getStatusCode().value());
                    }
                }));
            }
            List<String> out = new ArrayList<>();
            for (var f : fs) out.add(f.get(10, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /** QA-S2-03d / QA-05: 2 pagos distintos al mismo cargo, 50 repeticiones. */
    @RepeatedTest(50)
    @Timeout(10)
    void twoPaymentsSameChargeNoLostUpdate() throws Exception {
        var c = charge("1000.00", "2099-01-10T06:00:00Z");
        var p1 = payment("400.00", List.of(c.getId()));
        var p2 = payment("600.00", List.of(c.getId()));

        var results = runConcurrently(List.of(p1.getId(), p2.getId()));

        var after = chargeRepo.findById(c.getId()).orElseThrow();
        if (results.contains("409")) {
            // si se agotaron los reintentos, el pago perdedor sigue PENDING y se reprocesa
            String loser = results.get(0).equals("409") ? p1.getId() : p2.getId();
            assertThat(paymentRepo.findById(loser).orElseThrow().getReconciliationStatus())
                    .isEqualTo(ReconciliationStatus.PENDING);
            payments.reconcile(loser, true, "admin");
            after = chargeRepo.findById(c.getId()).orElseThrow();
        }
        assertThat(after.getPaidAmount()).isEqualByComparingTo("1000.00");
        assertThat(after.getPaidAmount().scale()).isEqualTo(2);
        assertThat(after.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(after.getAllocations()).hasSize(2);
    }

    /** QA-S2-03e: cruce P1[C1,C2] / P2[C2,C3] sin deadlock ni bucle. */
    @Test
    @Timeout(10)
    void crossedChargesExactSums() throws Exception {
        var c1 = charge("100.00", "2099-01-01T06:00:00Z");
        var c2 = charge("100.00", "2099-01-02T06:00:00Z");
        var c3 = charge("100.00", "2099-01-03T06:00:00Z");
        var p1 = payment("200.00", List.of(c2.getId(), c1.getId()));
        var p2 = payment("200.00", List.of(c3.getId(), c2.getId()));

        var results = runConcurrently(List.of(p1.getId(), p2.getId()));
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i).equals("409")) payments.reconcile(List.of(p1, p2).get(i).getId(), true, "admin");
        }

        BigDecimal total = BigDecimal.ZERO;
        for (var c : List.of(c1, c2, c3)) total = total.add(chargeRepo.findById(c.getId()).orElseThrow().getPaidAmount());
        BigDecimal credit = creditRepo.findById("u1").map(UnitCredit::getBalance).orElse(BigDecimal.ZERO);
        assertThat(total.add(credit)).isEqualByComparingTo("400.00");
        assertThat(total).isEqualByComparingTo("300.00");
    }

    /** QA-S2-03f: 2 sobrepagos simultáneos de $100 con crédito inicial 0 → 200. */
    @Test
    @Timeout(10)
    void concurrentOverpaymentsAccumulateCredit() throws Exception {
        var c1 = charge("50.00", "2099-01-01T06:00:00Z");
        var c2 = charge("50.00", "2099-01-01T06:00:00Z");
        var p1 = payment("150.00", List.of(c1.getId()));
        var p2 = payment("150.00", List.of(c2.getId()));

        var results = runConcurrently(List.of(p1.getId(), p2.getId()));
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i).equals("409")) payments.reconcile(List.of(p1, p2).get(i).getId(), true, "admin");
        }
        assertThat(creditRepo.findById("u1").orElseThrow().getBalance()).isEqualByComparingTo("200.00");
    }

    /** QA-S2-03f (consumo): el saldo nunca queda negativo. */
    @Test
    void creditNeverNegative() {
        credits.addCredit("org", "b1", "u1", new BigDecimal("100.00"));
        assertThatThrownBy(() -> credits.addCredit("org", "b1", "u1", new BigDecimal("-100.01")))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(creditRepo.findById("u1").orElseThrow().getBalance()).isEqualByComparingTo("100.00");
    }

    /** QA-S2-03h: caída a mitad (después de abonar los cargos) → la transacción revierte; reproceso exacto. */
    @Test
    void crashMidReconciliationRollsBackAndReprocessIsExact() {
        var c1 = charge("100.00", "2099-01-01T06:00:00Z");
        var c2 = charge("100.00", "2099-01-02T06:00:00Z");
        var p = payment("250.00", List.of(c1.getId(), c2.getId()));

        doThrow(new IllegalStateException("caída simulada")).when(credits).addCredit(any(), any(), any(), any());
        assertThatThrownBy(() -> payments.reconcile(p.getId(), true, "admin")).isInstanceOf(IllegalStateException.class);

        assertThat(paymentRepo.findById(p.getId()).orElseThrow().getReconciliationStatus())
                .isEqualTo(ReconciliationStatus.PENDING);
        assertThat(chargeRepo.findById(c1.getId()).orElseThrow().getPaidAmount()).isEqualByComparingTo("0");
        assertThat(chargeRepo.findById(c1.getId()).orElseThrow().getAllocations()).isEmpty();

        doCallRealMethod().when(credits).addCredit(any(), any(), any(), any());
        payments.reconcile(p.getId(), true, "admin");
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> payments.reconcile(p.getId(), true, "admin"))
                    .isInstanceOf(ResponseStatusException.class);
        }
        assertThat(chargeRepo.findById(c1.getId()).orElseThrow().getAllocations()).hasSize(1);
        assertThat(chargeRepo.findById(c2.getId()).orElseThrow().getAllocations()).hasSize(1);
        assertThat(creditRepo.findById("u1").orElseThrow().getBalance()).isEqualByComparingTo("50.00");
    }

    /** QA-S2-03i / QA-S2-03c: documento previo SIN version → la migración lo deja actualizable (update, no insert). */
    @Test
    void legacyDocumentWithoutVersionIsUpdatedNotDuplicated() {
        var legacy = new Document("orgId", "org").append("boardId", "b1").append("unitId", "u1")
                .append("type", "EXTRAORDINARY").append("amount", "100.00").append("paidAmount", "0")
                .append("status", "PENDING").append("dueDate", java.util.Date.from(Instant.parse("2099-01-01T06:00:00Z")));
        mongo.getDb().getCollection("charges").insertOne(legacy);
        Object id = legacy.get("_id");

        migrations.run();

        var c = chargeRepo.findById(id.toString()).orElseThrow();
        assertThat(c.getVersion()).isZero();
        var p = payment("100.00", List.of(c.getId()));
        payments.reconcile(p.getId(), true, "admin");

        assertThat(mongo.getDb().getCollection("charges").countDocuments(new Document("_id", id))).isEqualTo(1);
        assertThat(mongo.getDb().getCollection("charges").countDocuments()).isEqualTo(1);
        assertThat(chargeRepo.findById(id.toString()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.PAID);
    }

    /** reconcile-bulk con conflicto: la fila con error se reporta y el resto se procesa. */
    @Test
    void bulkReconcileKeepsWorkingPerRow() {
        var c = charge("100.00", "2099-01-01T06:00:00Z");
        var ok = payment("100.00", List.of(c.getId()));
        var done = payment("10.00", List.of(c.getId()));
        payments.reconcile(done.getId(), false, "Monto no coincide", "admin");

        var rows = payments.bulkReconcile("org", List.of(done.getId(), ok.getId()), true, "admin");
        assertThat(rows).extracting(r -> r.status()).containsExactly("ERROR", "OK");
    }
}
