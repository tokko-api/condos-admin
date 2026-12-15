package com.condos.billing.it;

import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.repository.UnitCreditRepository;
import com.condos.billing.service.PaymentService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2-09 (QA ronda 1): pruebas PROPIAS de las defensas que la transacción hacía redundantes.
 * <ul>
 *   <li>{@code @Version} en Charge y UnitCredit: una escritura con versión vieja → OptimisticLockingFailure.</li>
 *   <li>Llave de idempotencia {@code paymentId}: un cargo que ya tiene el abono de ese pago no lo recibe otra vez.</li>
 *   <li>El bean {@link Clock} del contexto está en America/Mexico_City.</li>
 * </ul>
 */
class VersionAndIdempotencyIT extends AbstractMongoIT {

    @Autowired ChargeRepository charges;
    @Autowired PaymentRepository payments;
    @Autowired UnitCreditRepository credits;
    @Autowired PaymentService paymentService;
    @Autowired MongoTemplate mongo;
    @Autowired Clock clock;

    @BeforeEach
    void clean() {
        for (String c : List.of("charges", "payments", "unit_credits")) mongo.getDb().getCollection(c).deleteMany(new Document());
    }

    @Test
    void chargeVersionConflict() {
        var saved = charges.save(Charge.newCharge("org", "b", "u", null, ChargeType.EXTRAORDINARY, "x",
                new BigDecimal("100.00"), null, Instant.parse("2099-01-01T06:00:00Z"), null, Instant.now()));
        var copyA = charges.findById(saved.getId()).orElseThrow();
        var copyB = charges.findById(saved.getId()).orElseThrow();
        copyA.setPaidAmount(new BigDecimal("10.00"));
        charges.save(copyA);
        copyB.setPaidAmount(new BigDecimal("20.00"));
        assertThatThrownBy(() -> charges.save(copyB)).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(charges.findById(saved.getId()).orElseThrow().getPaidAmount()).isEqualByComparingTo("10.00");
    }

    @Test
    void unitCreditVersionConflict() {
        credits.save(UnitCredit.builder().unitId("u").orgId("org").boardId("b").balance(BigDecimal.ZERO).build());
        var a = credits.findById("u").orElseThrow();
        var b = credits.findById("u").orElseThrow();
        a.setBalance(new BigDecimal("5.00"));
        credits.save(a);
        b.setBalance(new BigDecimal("7.00"));
        assertThatThrownBy(() -> credits.save(b)).isInstanceOf(OptimisticLockingFailureException.class);
    }

    @Test
    void existingAllocationOfSamePaymentIsNotAppliedAgain() {
        var p = payments.save(Payment.newPayment("org", "b", "u", new ArrayList<>(), new BigDecimal("50.00"),
                PaymentMethod.TRANSFER, null, Instant.now()));
        var c = Charge.newCharge("org", "b", "u", null, ChargeType.EXTRAORDINARY, "x", new BigDecimal("300.00"),
                null, Instant.parse("2099-01-01T06:00:00Z"), null, Instant.now());
        // estado parcial heredado (p. ej. de una versión sin transacción): el abono de p ya está aplicado
        c.getAllocations().add(ChargeAllocation.builder().paymentId(p.getId()).amount(new BigDecimal("50.00"))
                .appliedAt(Instant.now()).build());
        c.setPaidAmount(new BigDecimal("50.00"));
        c = charges.save(c);
        p.setChargeIds(List.of(c.getId()));
        payments.save(p);

        paymentService.reconcile(p.getId(), true, "adm");

        var after = charges.findById(c.getId()).orElseThrow();
        assertThat(after.getAllocations()).hasSize(1);
        assertThat(after.getPaidAmount()).isEqualByComparingTo("50.00");
    }

    @Test
    void contextClockIsMexicoCity() {
        assertThat(clock.getZone()).isEqualTo(ZoneId.of("America/Mexico_City"));
    }
}
