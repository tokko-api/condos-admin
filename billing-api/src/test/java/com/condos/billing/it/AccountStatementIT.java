package com.condos.billing.it;

import com.condos.billing.api.dto.AccountStatementResponse;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.repository.UnitCreditRepository;
import com.condos.billing.service.AccountStatementService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S3-05 (QA-B3/B4) con Mongo real: resumen por agregación ($toDecimal), sin truncar, cancelados excluidos,
 * sobrepago sin doble resta, aislamiento por org, paginación y CSV completo con escape de fórmulas.
 * "Hoy" lo da el reloj real; las fechas se fijan relativas a él (vencido = hace 30 días, futuro = en 30 días).
 */
class AccountStatementIT extends AbstractMongoIT {

    @Autowired MongoTemplate mongo;
    @Autowired ChargeRepository charges;
    @Autowired PaymentRepository payments;
    @Autowired UnitCreditRepository credits;
    @Autowired AccountStatementService service;

    static final Instant PAST = Instant.now().minus(30, ChronoUnit.DAYS);
    static final Instant FUTURE = Instant.now().plus(30, ChronoUnit.DAYS);

    @BeforeEach
    void clean() {
        for (String c : List.of("charges", "payments", "unit_credits")) {
            mongo.getDb().getCollection(c).deleteMany(new Document());
        }
        mongo.getDb().getCollection(mongo.getCollectionName(UnitCredit.class)).deleteMany(new Document());
    }

    private Charge charge(String org, String unit, ChargeStatus st, String amount, String paid, Instant due, String concept) {
        Charge c = Charge.newCharge(org, "B1", unit, null, ChargeType.EXTRAORDINARY, concept, new BigDecimal(amount),
                "2026-12", due, null, Instant.now());
        c.setStatus(st);
        c.setPaidAmount(new BigDecimal(paid));
        return charges.save(c);
    }

    private void payment(String org, String unit, String amount, ReconciliationStatus st, PaymentMethod m) {
        payments.save(Payment.builder().orgId(org).boardId("B1").unitId(unit).amount(new BigDecimal(amount))
                .method(m).reconciliationStatus(st).reportedAt(Instant.now()).createdAt(Instant.now()).build());
    }

    /** QA-S3-05a + QA-S3-05f: el ejemplo del Diseño → 2700.00; balance = overdue + upcoming. */
    @Test
    void designExampleIs2700() {
        charge("A", "U", ChargeStatus.PENDING, "1800.00", "0", FUTURE, "Cuota diciembre");
        charge("A", "U", ChargeStatus.PAID, "1800.00", "1800.00", PAST, "Cuota octubre");
        charge("A", "U", ChargeStatus.PARTIALLY_PAID, "1800.00", "900.00", PAST, "Cuota noviembre");
        var s = service.summary("A", "U");
        assertThat(s.balance()).isEqualByComparingTo("2700.00");
        assertThat(s.balance().scale()).isEqualTo(2);
        assertThat(s.overdue()).isEqualByComparingTo("900.00");     // parcial vencido (sin que corra el job)
        assertThat(s.upcoming()).isEqualByComparingTo("1800.00");
        assertThat(s.balance()).isEqualByComparingTo(s.overdue().add(s.upcoming()));
        assertThat(s.overdueCount()).isEqualTo(1);
        assertThat(s.totalCharged()).isEqualByComparingTo("5400.00");
        assertThat(s.nextDue()).isNotNull();
        assertThat(s.nextDue().concept()).isEqualTo("Cuota diciembre");
        assertThat(s.nextDue().remaining()).isEqualByComparingTo("1800.00");
    }

    /** QA-S3-05d [mut]: un CANCELLED de $5,000 no suma a saldo ni a Cargado, pero se lista. */
    @Test
    void cancelledIsExcludedButListed() {
        designExampleIs2700();
        charge("A", "U", ChargeStatus.CANCELLED, "5000.00", "0", PAST, "Cancelado");
        var st = service.forUnit("A", "U");
        assertThat(st.summary().balance()).isEqualByComparingTo("2700.00");
        assertThat(st.summary().totalCharged()).isEqualByComparingTo("5400.00");
        assertThat(st.balance()).isEqualByComparingTo("2700.00");
        assertThat(st.charges()).extracting(c -> c.status()).contains(ChargeStatus.CANCELLED);
    }

    /** QA-S3-05b/c [mut] (QA-B3): sobrepago → crédito 500, saldo 0 (nunca −500); cargo nuevo 300 → 300 / 500. */
    @Test
    void overpaymentIsNotSubtractedTwice() {
        charge("A", "U", ChargeStatus.PAID, "1000.00", "1000.00", PAST, "Cuota");
        payment("A", "U", "1500.00", ReconciliationStatus.RECONCILED, PaymentMethod.TRANSFER);
        credits.save(UnitCredit.builder().unitId("U").orgId("A").boardId("B1").balance(new BigDecimal("500.00")).build());
        var s = service.summary("A", "U");
        assertThat(s.balance()).isEqualByComparingTo("0.00");
        assertThat(s.creditBalance()).isEqualByComparingTo("500.00");
        assertThat(s.totalPaid()).isEqualByComparingTo("1500.00");

        charge("A", "U", ChargeStatus.PENDING, "300.00", "0", FUTURE, "Nuevo");
        s = service.summary("A", "U");
        assertThat(s.balance()).isEqualByComparingTo("300.00");
        assertThat(s.creditBalance()).isEqualByComparingTo("500.00");
    }

    /** A1 [mut]: centavos con $toDecimal (sin errores de punto flotante). */
    @Test
    void centsAreExact() {
        charge("A", "U", ChargeStatus.PENDING, "0.01", "0", FUTURE, "a");
        charge("A", "U", ChargeStatus.PENDING, "1250.50", "0", FUTURE, "b");
        charge("A", "U", ChargeStatus.PENDING, "0.10", "0", FUTURE, "c");
        charge("A", "U", ChargeStatus.PENDING, "0.20", "0", FUTURE, "d");
        assertThat(service.summary("A", "U").balance()).isEqualByComparingTo("1250.81").hasToString("1250.81");
    }

    /** QA-S3-05g [mut]: 600 cargos (20 pendientes después del 500) → 2000.00; paginación acotada. */
    @Test
    void sixHundredChargesAreNotTruncated() {
        List<Charge> batch = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            boolean pending = i >= 580;
            Charge c = Charge.newCharge("A", "B1", "U", null, ChargeType.EXTRAORDINARY, "C" + i, new BigDecimal("100.00"),
                    "2026-12", PAST.minus(600 - i, ChronoUnit.HOURS).plus(60, ChronoUnit.DAYS), null, Instant.now());
            c.setStatus(pending ? ChargeStatus.PENDING : ChargeStatus.PAID);
            c.setPaidAmount(pending ? BigDecimal.ZERO : new BigDecimal("100.00"));
            batch.add(c);
        }
        charges.saveAll(batch);
        var st = service.forUnit("A", "U", 0, 100, 0, 100, Sort.Direction.ASC);
        assertThat(st.summary().balance()).isEqualByComparingTo("2000.00");
        assertThat(st.charges()).hasSize(100);
        assertThat(st.chargesPage().totalElements()).isEqualTo(600);
        assertThat(st.chargesPage().totalPages()).isEqualTo(6);
        assertThat(service.forUnit("A", "U", 0, 1000, 0, 100, Sort.Direction.ASC).charges()).hasSize(100); // se recorta
        assertThatThrownBy(() -> service.forUnit("A", "U", -1, 100, 0, 100, Sort.Direction.ASC))
                .isInstanceOf(ResponseStatusException.class);
        // QA-S3-05h: CSV con las 600 filas
        String csv = service.toCsv("A", "U");
        long rows = csv.lines().filter(l -> l.startsWith("C") && l.contains(",2026-12,")).count();
        assertThat(rows).isEqualTo(600);
    }

    /** QA-S3-05k [mut]: datos de la misma unidad en otra org no suman (ni el crédito). */
    @Test
    void otherOrgDoesNotLeak() {
        charge("A", "U", ChargeStatus.PENDING, "100.00", "0", FUTURE, "mio");
        charge("Z", "U", ChargeStatus.PENDING, "9999.00", "0", FUTURE, "ajeno");
        payment("Z", "U", "50.00", ReconciliationStatus.RECONCILED, PaymentMethod.CASH);
        credits.save(UnitCredit.builder().unitId("U").orgId("Z").boardId("B9").balance(new BigDecimal("70.00")).build());
        var st = service.forUnit("A", "U");
        assertThat(st.summary().balance()).isEqualByComparingTo("100.00");
        assertThat(st.summary().totalPaid()).isEqualByComparingTo("0.00");
        assertThat(st.summary().creditBalance()).isEqualByComparingTo("0.00");
        assertThat(st.charges()).singleElement().satisfies(c -> assertThat(c.orgId()).isEqualTo("A"));
    }

    /** QA-S3-05i: nextDue null sin pendientes o si todos están vencidos. */
    @Test
    void nextDueIsNullWhenEverythingIsOverdue() {
        charge("A", "U", ChargeStatus.OVERDUE, "100.00", "0", PAST, "vencido");
        var s = service.summary("A", "U");
        assertThat(s.nextDue()).isNull();
        assertThat(s.overdueCount()).isEqualTo(1);
        assertThat(service.summary("A", "VACIA").nextDue()).isNull();
        assertThat(service.summary("A", "VACIA").balance()).isEqualByComparingTo("0.00");
    }

    /** QA-S3-05h: escape de fórmulas, estados y métodos en español, montos con punto y sin miles. */
    @Test
    void csvEscapesFormulasAndTranslates() {
        for (String concept : List.of("=1+1", "+cmd", "-2", "@SUM", "\tTab")) {
            charge("A", "U", ChargeStatus.PENDING, "1234.5", "0", FUTURE, concept);
        }
        payment("A", "U", "10", ReconciliationStatus.PENDING, PaymentMethod.TRANSFER);
        String csv = service.toCsv("A", "U");
        assertThat(csv).contains("'=1+1,", "'+cmd,", "'-2,", "'@SUM,", "'\tTab,")
                .contains(",1234.50,0.00,Pendiente")
                .contains(",10.00,Transferencia,En revisión")
                .doesNotContain("PENDING", "TRANSFER", "1,234");
    }

    /** S2-05 (movido de OverdueBalancesTest): OVERDUE sigue contando como saldo pendiente. */
    @Test
    void overdueStillCountsAsBalance() {
        Charge c = charge("A", "U", ChargeStatus.PENDING, "500.00", "0", PAST, "x");
        BigDecimal before = service.summary("A", "U").balance();
        c.setStatus(ChargeStatus.OVERDUE);
        charges.save(c);
        assertThat(service.summary("A", "U").balance()).isEqualByComparingTo(before).isEqualByComparingTo("500.00");
    }

    /** Compatibilidad: forUnit(org, unit) mantiene los campos de siempre. */
    @Test
    void legacyFieldsArePresent() {
        charge("A", "U", ChargeStatus.PENDING, "10.00", "0", FUTURE, "x");
        AccountStatementResponse st = service.forUnit("A", "U");
        assertThat(st.unitId()).isEqualTo("U");
        assertThat(st.boardId()).isEqualTo("B1");
        assertThat(st.totalCharged()).isEqualByComparingTo("10.00");
        assertThat(st.creditBalance()).isEqualByComparingTo("0.00");
    }
}
