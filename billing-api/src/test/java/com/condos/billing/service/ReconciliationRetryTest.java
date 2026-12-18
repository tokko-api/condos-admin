package com.condos.billing.service;

import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.time.BusinessCalendar;
import com.mongodb.MongoException;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.mongodb.UncategorizedMongoDbException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S2-03 (ARQ-01): reintentos, idempotencia por paymentId, orden determinista, montos (QA-S2-03g/h/j). */
@ExtendWith(OutputCaptureExtension.class)
class ReconciliationRetryTest {

    static final ZoneId MX = ZoneId.of("America/Mexico_City");

    PaymentRepository paymentRepo;
    ChargeRepository chargeRepo;
    CreditService credits;
    MongoTemplate mongo;
    BusinessCalendar calendar;
    Map<String, Charge> store;
    Map<String, Payment> paymentStore;

    @BeforeEach
    void setUp() {
        paymentRepo = mock(PaymentRepository.class);
        chargeRepo = mock(ChargeRepository.class);
        credits = mock(CreditService.class);
        mongo = mock(MongoTemplate.class);
        calendar = new BusinessCalendar(Clock.fixed(Instant.parse("2027-02-05T18:00:00Z"), MX));
        store = new HashMap<>();
        paymentStore = new HashMap<>();
        when(chargeRepo.findById(anyString())).thenAnswer(i -> Optional.ofNullable(store.get(i.<String>getArgument(0))));
        when(chargeRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(paymentRepo.findById(anyString())).thenAnswer(i -> Optional.ofNullable(paymentStore.get(i.<String>getArgument(0))));
        // claim: PENDING → RECONCILED (como el findAndModify real)
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Payment.class)))
                .thenAnswer(inv -> {
                    String id = String.valueOf(((Query) inv.getArgument(0)).getQueryObject().get("id"));
                    Payment p = paymentStore.get(id);
                    if (p == null || p.getReconciliationStatus() != ReconciliationStatus.PENDING) return null;
                    Document set = (Document) ((Update) inv.getArgument(1)).getUpdateObject().get("$set");
                    p.setReconciliationStatus(ReconciliationStatus.valueOf((String) set.get("reconciliationStatus")));
                    return p;
                });
    }

    private ReconciliationTx tx() {
        return new ReconciliationTx(chargeRepo, credits, mongo, new ChargeStatusPolicy(calendar), calendar);
    }

    private Charge charge(String id, String amount, String due) {
        Charge c = Charge.newCharge("A", "B", "U", "fs", ChargeType.REGULAR, "Cuota", new BigDecimal(amount),
                "2027-02", Instant.parse(due), null, Instant.EPOCH);
        c.setId(id);
        store.put(id, c);
        return c;
    }

    private Payment payment(String id, String amount, String... chargeIds) {
        Payment p = Payment.newPayment("A", "B", "U", List.of(chargeIds), new BigDecimal(amount), PaymentMethod.TRANSFER, null, Instant.EPOCH);
        p.setId(id);
        paymentStore.put(id, p);
        return p;
    }

    // ---------- QA-S2-03g: reintentos agotados → 409, pago reprocesable, log.warn con paymentId ----------

    @Test
    void exhaustedRetriesAre409AndPaymentStaysPending(CapturedOutput out) {
        payment("p1", "100.00");
        ReconciliationTx tx = mock(ReconciliationTx.class);
        when(tx.reconcile(any(), anyBoolean(), any(), any())).thenThrow(new OptimisticLockingFailureException("v"));
        var service = new PaymentServiceImpl(paymentRepo, chargeRepo, tx, calendar);

        assertThatThrownBy(() -> service.reconcile("p1", true, "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(409))
                .hasMessageContaining("operación simultánea")
                .hasMessageNotContaining("version");
        verify(tx, times(ConcurrencyRetry.MAX_ATTEMPTS)).reconcile("p1", true, null, "admin");
        assertThat(paymentStore.get("p1").getReconciliationStatus()).isEqualTo(ReconciliationStatus.PENDING);
        assertThat(out.getAll()).contains("paymentId=p1");
    }

    @Test
    void retrySucceedsOnSecondAttempt() {
        payment("p1", "100.00");
        ReconciliationTx tx = mock(ReconciliationTx.class);
        when(tx.reconcile(any(), anyBoolean(), any(), any()))
                .thenThrow(new DuplicateKeyException("unit_credits"))
                .thenReturn(paymentStore.get("p1"));
        var service = new PaymentServiceImpl(paymentRepo, chargeRepo, tx, calendar);

        assertThat(service.reconcile("p1", true, "admin")).isNotNull();
        verify(tx, times(2)).reconcile("p1", true, null, "admin");
    }

    @Test
    void nonRetryableErrorsPropagateImmediately() {
        payment("p1", "100.00");
        ReconciliationTx tx = mock(ReconciliationTx.class);
        when(tx.reconcile(any(), anyBoolean(), any(), any())).thenThrow(new IllegalStateException("boom"));
        var service = new PaymentServiceImpl(paymentRepo, chargeRepo, tx, calendar);

        assertThatThrownBy(() -> service.reconcile("p1", true, "admin")).isInstanceOf(IllegalStateException.class);
        verify(tx, times(1)).reconcile(any(), anyBoolean(), any(), any());
    }

    @Test
    void retryableClassification() {
        var transientMongo = new MongoException(112, "WriteConflict");
        transientMongo.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
        var unknownCommit = new MongoException(50, "x");
        unknownCommit.addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);

        assertThat(ConcurrencyRetry.isRetryable(new OptimisticLockingFailureException("x"))).isTrue();
        assertThat(ConcurrencyRetry.isRetryable(new DuplicateKeyException("x"))).isTrue();
        assertThat(ConcurrencyRetry.isRetryable(new UncategorizedMongoDbException("x", transientMongo))).isTrue();
        assertThat(ConcurrencyRetry.isRetryable(unknownCommit)).isTrue();
        assertThat(ConcurrencyRetry.isRetryable(new MongoException(1, "x"))).isFalse();
        assertThat(ConcurrencyRetry.isRetryable(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT))).isFalse();
    }

    @Test
    void backoffBetweenAttemptsIsBounded() {
        var sleeps = new java.util.ArrayList<Long>();
        var retry = new ConcurrencyRetry(3, sleeps::add);
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> retry.run(() -> { calls.incrementAndGet(); throw new OptimisticLockingFailureException("x"); }))
                .isInstanceOf(ConcurrencyRetry.ExhaustedException.class);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(sleeps).hasSize(2).allSatisfy(ms -> assertThat(ms).isBetween(20L, 80L));
    }

    // ---------- QA-S2-03h: idempotencia por paymentId ----------

    @Test
    void reprocessDoesNotReapplyAllocationsAlreadyApplied() {
        charge("c1", "100.00", "2027-02-10T06:00:00Z");
        charge("c2", "100.00", "2027-02-11T06:00:00Z");
        payment("p1", "200.00", "c1", "c2");
        // caída simulada SIN transacción (peor caso): c1 quedó abonado y luego falló c2
        when(chargeRepo.save(argThat(c -> c != null && "c2".equals(c.getId()))))
                .thenThrow(new IllegalStateException("caída simulada"))
                .thenAnswer(i -> i.getArgument(0));
        assertThatThrownBy(() -> tx().reconcile("p1", true, null, "admin")).isInstanceOf(IllegalStateException.class);
        paymentStore.get("p1").setReconciliationStatus(ReconciliationStatus.PENDING); // reprocesable

        tx().reconcile("p1", true, null, "admin");

        assertThat(store.get("c1").getAllocations()).hasSize(1);
        assertThat(store.get("c1").getPaidAmount()).isEqualByComparingTo("100.00");
        assertThat(store.get("c2").getAllocations()).hasSize(1);
        assertThat(store.get("c2").getPaidAmount()).isEqualByComparingTo("100.00");
    }

    @Test
    void allocationsRecordPaymentIdAndKeepInvariant() {
        var c = charge("c1", "1000.00", "2027-02-10T06:00:00Z");
        payment("p1", "400.00", "c1");
        payment("p2", "600.00", "c1");
        tx().reconcile("p1", true, null, "a");
        tx().reconcile("p2", true, null, "a");

        assertThat(c.getAllocations()).extracting(ChargeAllocation::getPaymentId).containsExactly("p1", "p2");
        BigDecimal sum = c.getAllocations().stream().map(ChargeAllocation::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(c.getPaidAmount()).isEqualByComparingTo(sum).isEqualByComparingTo("1000.00");
        assertThat(c.getStatus()).isEqualTo(ChargeStatus.PAID);
        verifyNoInteractions(credits);
    }

    @Test
    void deterministicOrderByDueDateThenId() {
        var b = charge("b", "100.00", "2027-02-10T06:00:00Z");
        var a = charge("a", "100.00", "2027-02-10T06:00:00Z");
        var z = charge("z", "100.00", "2027-01-10T06:00:00Z");
        payment("p1", "150.00", "b", "a", "z");
        tx().reconcile("p1", true, null, "x");
        assertThat(z.getPaidAmount()).isEqualByComparingTo("100.00");
        assertThat(a.getPaidAmount()).isEqualByComparingTo("50.00");
        assertThat(b.getPaidAmount()).isEqualByComparingTo("0");
    }

    @Test
    void overdueChargeWithPartialPaymentStaysOverdue() {
        var c = charge("c1", "100.00", "2027-02-01T06:00:00Z"); // venció; hoy es 5-feb en CDMX
        c.setStatus(ChargeStatus.OVERDUE);
        payment("p1", "30.00", "c1");
        tx().reconcile("p1", true, null, "x");
        assertThat(c.getStatus()).isEqualTo(ChargeStatus.OVERDUE);
        payment("p2", "70.00", "c1");
        tx().reconcile("p2", true, null, "x");
        assertThat(c.getStatus()).isEqualTo(ChargeStatus.PAID);
    }

    @Test
    void cancelledChargesAreNotPaid() {
        var c = charge("c1", "100.00", "2027-02-10T06:00:00Z");
        c.setStatus(ChargeStatus.CANCELLED);
        payment("p1", "100.00", "c1");
        tx().reconcile("p1", true, null, "x");
        assertThat(c.getPaidAmount()).isEqualByComparingTo("0");
        verify(credits).addCredit(eq("A"), eq("B"), eq("U"), argThat(v -> v.compareTo(new BigDecimal("100.00")) == 0));
    }

    // ---------- QA-S2-03j: montos al centavo ----------

    @Test
    void centsAreExact() {
        var tiny = charge("t", "0.01", "2027-02-10T06:00:00Z");
        payment("p0", "0.01", "t");
        tx().reconcile("p0", true, null, "x");
        assertThat(tiny.getStatus()).isEqualTo(ChargeStatus.PAID);

        var big = charge("c", "1250.50", "2027-02-10T06:00:00Z");
        payment("p1", "1250.49", "c");
        tx().reconcile("p1", true, null, "x");
        assertThat(big.getStatus()).isEqualTo(ChargeStatus.PARTIALLY_PAID);
        payment("p2", "0.01", "c");
        tx().reconcile("p2", true, null, "x");
        assertThat(big.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(big.getPaidAmount()).isEqualByComparingTo("1250.50");
        assertThat(big.getPaidAmount().scale()).isEqualTo(2);
    }

    @Test
    void rejectDoesNotTouchCharges() {
        var c = charge("c1", "100.00", "2027-02-10T06:00:00Z");
        payment("p1", "100.00", "c1");
        tx().reconcile("p1", false, "Comprobante ilegible", "x");
        assertThat(c.getPaidAmount()).isEqualByComparingTo("0");
        assertThat(paymentStore.get("p1").getReconciliationStatus()).isEqualTo(ReconciliationStatus.REJECTED);
        verify(chargeRepo, never()).save(any());
    }

    /** S2-09 (mutación de QA): la llave paymentId se ejercita aunque el cargo todavía deba saldo. */
    @Test
    void existingAllocationForSamePaymentIsSkippedEvenIfChargeStillOwes() {
        var c = charge("c1", "300.00", "2027-02-10T06:00:00Z");
        c.getAllocations().add(ChargeAllocation.builder().paymentId("p1").amount(new BigDecimal("50.00")).appliedAt(Instant.EPOCH).build());
        c.setPaidAmount(new BigDecimal("50.00"));
        payment("p1", "50.00", "c1");

        tx().reconcile("p1", true, null, "x");

        assertThat(c.getAllocations()).hasSize(1);
        assertThat(c.getPaidAmount()).isEqualByComparingTo("50.00");
        verify(chargeRepo, never()).save(any());
    }
}
