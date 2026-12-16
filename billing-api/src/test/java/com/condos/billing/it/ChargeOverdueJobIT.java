package com.condos.billing.it;

import com.condos.billing.jobs.ChargeOverdueJob;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.service.PaymentService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** S2-05 con Mongo real: QA-S2-05k/l/m/n. */
class ChargeOverdueJobIT extends AbstractMongoIT {

    @Autowired ChargeOverdueJob job;
    @Autowired ChargeRepository charges;
    @Autowired PaymentRepository payments;
    @Autowired PaymentService paymentService;
    @Autowired MongoTemplate mongo;

    @BeforeEach
    void clean() {
        mongo.getDb().getCollection("charges").deleteMany(new Document());
        mongo.getDb().getCollection("payments").deleteMany(new Document());
    }

    private Charge charge(ChargeStatus status, Instant due, String paid) {
        Charge c = Charge.newCharge("org", "b", "u", null, ChargeType.EXTRAORDINARY, "x", new BigDecimal("100.00"),
                null, due, null, Instant.now());
        c.setStatus(status);
        c.setPaidAmount(new BigDecimal(paid));
        return charges.save(c);
    }

    @Test
    void marksOnlyOpenPastDueAndIsIdempotent() throws Exception {
        Instant past = Instant.now().minus(10, ChronoUnit.DAYS);
        Instant future = Instant.now().plus(10, ChronoUnit.DAYS);
        var pending = charge(ChargeStatus.PENDING, past, "0");
        var partial = charge(ChargeStatus.PARTIALLY_PAID, past, "10.00");
        var paid = charge(ChargeStatus.PAID, past, "100.00");
        var cancelled = charge(ChargeStatus.CANCELLED, past, "0");
        var notYet = charge(ChargeStatus.PARTIALLY_PAID, future, "10.00");

        // QA-S2-05l: dos ejecuciones concurrentes + una más → mismo conteo final
        var a = CompletableFuture.supplyAsync(() -> job.run("a"));
        var b = CompletableFuture.supplyAsync(() -> job.run("b"));
        assertThat(a.get() + b.get()).isEqualTo(2);
        assertThat(job.run("again")).isZero();

        assertThat(charges.findById(pending.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.OVERDUE);
        assertThat(charges.findById(partial.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.OVERDUE);
        assertThat(charges.findById(paid.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(charges.findById(cancelled.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.CANCELLED);
        assertThat(charges.findById(notYet.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.PARTIALLY_PAID);
        assertThat(charges.findById(pending.getId()).orElseThrow().getVersion()).isEqualTo(pending.getVersion() + 1);
    }

    /** QA-S2-05k: abono parcial sobre OVERDUE → sigue OVERDUE; liquidación → PAID. */
    @Test
    void overduePartialStaysOverdueThenPaid() {
        var c = charge(ChargeStatus.PENDING, Instant.now().minus(5, ChronoUnit.DAYS), "0");
        job.run("t");
        var p1 = payments.save(Payment.newPayment("org", "b", "u", List.of(c.getId()), new BigDecimal("30.00"),
                PaymentMethod.TRANSFER, null, Instant.now()));
        paymentService.reconcile(p1.getId(), true, "adm");
        assertThat(charges.findById(c.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.OVERDUE);
        var p2 = payments.save(Payment.newPayment("org", "b", "u", List.of(c.getId()), new BigDecimal("70.00"),
                PaymentMethod.TRANSFER, null, Instant.now()));
        paymentService.reconcile(p2.getId(), true, "adm");
        assertThat(charges.findById(c.getId()).orElseThrow().getStatus()).isEqualTo(ChargeStatus.PAID);
    }
}
