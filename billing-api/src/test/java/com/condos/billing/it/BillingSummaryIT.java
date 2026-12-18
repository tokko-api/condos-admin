package com.condos.billing.it;

import com.condos.billing.api.dto.BillingSummaryRes;
import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.service.PaymentService;
import com.condos.billing.stats.BillingStatsService;
import com.condos.billing.time.BusinessCalendar;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S5-01 (S3-08) con Mongo real: totales conocidos del resumen de cobranza, aislamiento entre dos orgs sembradas
 * (los totales de A no incluyen nada de B), periodo explícito y motivo de rechazo persistido.
 */
class BillingSummaryIT extends AbstractMongoIT {

    @Autowired MongoTemplate mongo;
    @Autowired ChargeRepository charges;
    @Autowired PaymentRepository payments;
    @Autowired BillingStatsService stats;
    @Autowired PaymentService paymentService;
    @Autowired BusinessCalendar calendar;

    static final Instant PAST = Instant.now().minus(30, ChronoUnit.DAYS);
    static final Instant FUTURE = Instant.now().plus(30, ChronoUnit.DAYS);

    YearMonth p;

    @BeforeEach
    void seed() {
        for (String c : List.of("charges", "payments", "unit_credits")) {
            mongo.getDb().getCollection(c).deleteMany(new Document());
        }
        p = calendar.currentPeriod();
        String cur = p.toString();
        String prev = p.minusMonths(1).toString();
        Instant prevMonth = calendar.startOfDay(p.atDay(1)).minus(1, ChronoUnit.HOURS);

        // ---- Org A ----
        charge("A", "A1", "U1", cur, "1000.00", "1000.00", ChargeStatus.PAID, FUTURE);
        charge("A", "A1", "U2", cur, "1000.00", "400.00", ChargeStatus.PARTIALLY_PAID, FUTURE);
        charge("A", "A1", "U2", prev, "1000.00", "0", ChargeStatus.PENDING, PAST);           // vencido (sin job)
        charge("A", "A2", "U3", cur, "500.00", "0", ChargeStatus.PENDING, FUTURE);
        charge("A", "A1", "U1", cur, "999.00", "0", ChargeStatus.CANCELLED, PAST);           // no cuenta
        charge("A", "A1", "U4", p.plusMonths(1).toString(), "700.00", "0", ChargeStatus.PENDING, FUTURE); // después de p

        payment("A", "1400.00", ReconciliationStatus.RECONCILED, Instant.now());
        payment("A", "300.00", ReconciliationStatus.RECONCILED, prevMonth);
        payment("A", "250.00", ReconciliationStatus.PENDING, null);
        payment("A", "350.00", null, null);                                                  // legado = PENDING
        payment("A", "99.00", ReconciliationStatus.REJECTED, Instant.now());

        // ---- Org B (montos enormes: si se filtran, los totales de A los delatan) ----
        charge("B", "A1", "U1", cur, "99999.00", "0", ChargeStatus.OVERDUE, PAST);
        charge("B", "B1", "U9", prev, "88888.00", "0", ChargeStatus.PENDING, PAST);
        payment("B", "77777.00", ReconciliationStatus.RECONCILED, Instant.now());
        payment("B", "66666.00", ReconciliationStatus.PENDING, null);
    }

    private void charge(String org, String board, String unit, String period, String amount, String paid,
                        ChargeStatus st, Instant due) {
        Charge c = Charge.newCharge(org, board, unit, null, ChargeType.REGULAR, "Cuota", new BigDecimal(amount),
                period, due, null, Instant.now());
        c.setFeeScheduleId("fs-" + org + "-" + unit + "-" + period + "-" + amount);
        c.setStatus(st);
        c.setPaidAmount(new BigDecimal(paid));
        charges.save(c);
    }

    private Payment payment(String org, String amount, ReconciliationStatus st, Instant reconciledAt) {
        return payments.save(Payment.builder().orgId(org).boardId("A1").unitId("U1").amount(new BigDecimal(amount))
                .method(PaymentMethod.TRANSFER).reconciliationStatus(st).reconciledAt(reconciledAt)
                .reportedAt(Instant.now()).createdAt(Instant.now()).build());
    }

    @Test
    void knownTotalsForOrgA() {
        BillingSummaryRes s = stats.summary("A", null);

        assertThat(s.period()).isEqualTo(p.toString());
        assertThat(s.collected()).isEqualByComparingTo("1400.00");
        assertThat(s.collected().scale()).isEqualTo(2);
        assertThat(s.collectedPrevious()).isEqualByComparingTo("300.00");
        assertThat(s.outstanding()).isEqualByComparingTo("2100.00");          // 600 + 1000 + 500
        assertThat(s.unitsWithBalance()).isEqualTo(2);                        // U2, U3
        assertThat(s.delinquencyRate()).isEqualTo(40.0);                      // 1000 / (1000+1000+500)
        assertThat(s.pendingReconciliation().count()).isEqualTo(2);
        assertThat(s.pendingReconciliation().amount()).isEqualByComparingTo("600.00");

        assertThat(s.byBoard()).containsExactly(
                new BillingSummaryRes.BoardSummary("A1", 2, 70.0, 1, 2),    // 1400 / 2000; U2 morosa; 2 por conciliar
                new BillingSummaryRes.BoardSummary("A2", 1, 0.0, 0, 0));
    }

    @Test
    void orgBTotalsDoNotLeakIntoA() {
        BillingSummaryRes a = stats.summary("A", null);
        assertThat(a.collected()).isLessThan(new BigDecimal("77777"));
        assertThat(a.outstanding()).isLessThan(new BigDecimal("88888"));
        assertThat(a.pendingReconciliation().amount()).isLessThan(new BigDecimal("66666"));

        BillingSummaryRes b = stats.summary("B", null);
        assertThat(b.collected()).isEqualByComparingTo("77777.00");
        assertThat(b.outstanding()).isEqualByComparingTo("188887.00");
        assertThat(b.pendingReconciliation().count()).isEqualTo(1);
        assertThat(b.byBoard()).extracting(BillingSummaryRes.BoardSummary::boardId).containsExactly("A1", "B1");
        assertThat(b.delinquencyRate()).isEqualTo(100.0);
    }

    @Test
    void explicitPreviousPeriod() {
        BillingSummaryRes s = stats.summary("A", p.minusMonths(1).toString());
        assertThat(s.collected()).isEqualByComparingTo("300.00");
        assertThat(s.outstanding()).isEqualByComparingTo("1000.00");          // solo el cargo de prev
        assertThat(s.byBoard()).containsExactly(new BillingSummaryRes.BoardSummary("A1", 1, 0.0, 1, 2));
    }

    @Test
    void boardWithOnlyPendingPaymentsIsListed() {
        payments.save(Payment.builder().orgId("A").boardId("A9").unitId("U7").amount(new BigDecimal("5.00"))
                .method(PaymentMethod.CASH).reconciliationStatus(ReconciliationStatus.PENDING)
                .reportedAt(Instant.now()).createdAt(Instant.now()).build());
        assertThat(stats.summary("A", null).byBoard())
                .contains(new BillingSummaryRes.BoardSummary("A9", 0, 0.0, 0, 1));
    }

    @Test
    void emptyOrgIsAllZeros() {
        BillingSummaryRes s = stats.summary("Z", null);
        assertThat(s.collected()).isEqualByComparingTo("0");
        assertThat(s.outstanding()).isEqualByComparingTo("0");
        assertThat(s.delinquencyRate()).isZero();
        assertThat(s.pendingReconciliation().count()).isZero();
        assertThat(s.byBoard()).isEmpty();
    }

    @Test
    void invalidPeriodIs400() {
        assertThatThrownBy(() -> stats.summary("A", "2026-13")).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void rejectionStoresReasonAndRejectedBy() {
        Payment pend = payment("A", "10.00", ReconciliationStatus.PENDING, null);
        paymentService.reconcile(pend.getId(), false, "  El monto no coincide  ", "admin-sub");
        Payment saved = payments.findById(pend.getId()).orElseThrow();
        assertThat(saved.getReconciliationStatus()).isEqualTo(ReconciliationStatus.REJECTED);
        assertThat(saved.getRejectionReason()).isEqualTo("El monto no coincide");
        assertThat(saved.getRejectedBy()).isEqualTo("admin-sub");
    }

    @Test
    void approvalKeepsWorkingWithoutReason() {
        Payment pend = payment("A", "10.00", ReconciliationStatus.PENDING, null);
        paymentService.reconcile(pend.getId(), true, "admin-sub");
        Payment saved = payments.findById(pend.getId()).orElseThrow();
        assertThat(saved.getReconciliationStatus()).isEqualTo(ReconciliationStatus.RECONCILED);
        assertThat(saved.getRejectionReason()).isNull();
    }
}
