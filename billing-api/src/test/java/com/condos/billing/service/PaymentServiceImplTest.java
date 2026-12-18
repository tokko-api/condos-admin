package com.condos.billing.service;

import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.model.ChargeType;
import com.condos.billing.model.Payment;
import com.condos.billing.model.PaymentMethod;
import com.condos.billing.model.ReconciliationStatus;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import com.condos.billing.time.BusinessCalendar;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PaymentServiceImplTest {

    PaymentRepository paymentRepo;
    ChargeRepository chargeRepo;
    CreditService credits;
    MongoTemplate mongo;
    PaymentServiceImpl service;
    ReconciliationTx tx;
    BusinessCalendar calendar;
    private final Object mongoLock = new Object();

    @BeforeEach
    void setUp() {
        paymentRepo = mock(PaymentRepository.class);
        chargeRepo = mock(ChargeRepository.class);
        credits = mock(CreditService.class);
        mongo = mock(MongoTemplate.class);
        calendar = new BusinessCalendar(Clock.fixed(Instant.parse("2026-12-01T18:00:00Z"), ZoneId.of("America/Mexico_City")));
        tx = new ReconciliationTx(chargeRepo, credits, mongo, new ChargeStatusPolicy(calendar), calendar);
        service = new PaymentServiceImpl(paymentRepo, chargeRepo, tx, calendar);
        when(paymentRepo.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        // Fake atómico de findAndModify: aplica $set solo si el pago sigue PENDING/null.
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Payment.class)))
                .thenAnswer(inv -> {
                    Query q = inv.getArgument(0);
                    Update u = inv.getArgument(1);
                    String id = String.valueOf(q.getQueryObject().get("id"));
                    synchronized (mongoLock) {
                        Payment p = paymentRepo.findById(id).orElse(null);
                        if (p == null || (p.getReconciliationStatus() != null
                                && p.getReconciliationStatus() != ReconciliationStatus.PENDING)) {
                            return null;
                        }
                        Document set = (Document) u.getUpdateObject().get("$set");
                        p.setReconciliationStatus(ReconciliationStatus.valueOf((String) set.get("reconciliationStatus")));
                        p.setReconciledBy((String) set.get("reconciledBy"));
                        return p;
                    }
                });
    }

    static Payment pending(String id, String orgId, BigDecimal amount, List<String> chargeIds) {
        Payment p = Payment.newPayment(orgId, "A1", "A1-1", chargeIds, amount, PaymentMethod.TRANSFER, null, Instant.EPOCH);
        p.setId(id);
        p.setReconciliationStatus(ReconciliationStatus.PENDING);
        return p;
    }

    // ---------- S1-04 / QA-11 ----------

    @Test
    void qa11_bulkReconcileSkipsPaymentsOfOtherOrg() {
        var pa = pending("pA", "A", new BigDecimal("10.00"), List.of());
        var pb = pending("pB", "B", new BigDecimal("10.00"), List.of());
        when(paymentRepo.findById("pA")).thenReturn(Optional.of(pa));
        when(paymentRepo.findById("pB")).thenReturn(Optional.of(pb));

        var rows = service.bulkReconcile("A", List.of("pA", "pB"), true, "admin");

        assertThat(rows).extracting(r -> r.status()).containsExactly("OK", "ERROR");
        assertThat(pb.getReconciliationStatus()).isEqualTo(ReconciliationStatus.PENDING);
        verify(paymentRepo, never()).save(pb);
    }

    // ---------- S1-05 / QA-B1: conciliación idempotente ----------

    private final Map<String, Charge> store = new HashMap<>();

    private Charge charge(String id, String amount, Instant due) {
        Charge c = Charge.newCharge("A", "A1", "A1-1", "fs", ChargeType.REGULAR, "Cuota",
                new BigDecimal(amount), "2026-12", due, null, Instant.EPOCH);
        c.setId(id);
        store.put(id, c);
        when(chargeRepo.findById(id)).thenAnswer(inv -> Optional.ofNullable(store.get(id)));
        return c;
    }

    private static int status(Throwable t) {
        return ((ResponseStatusException) t).getStatusCode().value();
    }

    @Test
    void qa01_reconcileTwiceIs409AndAppliesOnlyOnce() {
        charge("c1", "1250.50", Instant.parse("2026-12-10T00:00:00Z"));
        var p = pending("p1", "A", new BigDecimal("1500.00"), List.of("c1"));
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p));

        service.reconcile("p1", true, "admin");
        assertThatThrownBy(() -> service.reconcile("p1", true, "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.CONFLICT.value()))
                .hasMessageContaining("ya fue conciliado");

        verify(chargeRepo, times(1)).save(any(Charge.class));
        verify(credits, times(1)).addCredit(any(), any(), any(), any());
        verify(mongo, times(1)).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Payment.class));
    }

    /** S5-01: rechazar sin motivo válido → 400 antes de leer o escribir nada (individual y masivo). */
    @Test
    void s501_rejectWithoutValidReasonIs400AndNothingIsTouched() {
        for (String bad : new String[]{null, "", "ab", "ver https://x.test"}) {
            assertThatThrownBy(() -> service.reconcile("p1", false, bad, "admin"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST.value()));
            assertThatThrownBy(() -> service.bulkReconcile("A", List.of("p1"), false, bad, "admin"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST.value()));
        }
        verifyNoInteractions(paymentRepo, chargeRepo, credits, mongo);
    }

    @Test
    void qa02_rejectingReconciledPaymentIs409AndStateUnchanged() {
        var p = pending("p1", "A", new BigDecimal("10.00"), List.of());
        p.setReconciliationStatus(ReconciliationStatus.RECONCILED);
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p));

        assertThatThrownBy(() -> service.reconcile("p1", false, "Comprobante ilegible", "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.CONFLICT.value()));
        assertThat(p.getReconciliationStatus()).isEqualTo(ReconciliationStatus.RECONCILED);
        verify(paymentRepo, never()).save(any());
        verifyNoInteractions(credits, mongo);
    }

    @Test
    void approvingRejectedPaymentIs409() {
        var p = pending("p1", "A", new BigDecimal("10.00"), List.of());
        p.setReconciliationStatus(ReconciliationStatus.REJECTED);
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p));

        assertThatThrownBy(() -> service.reconcile("p1", true, "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("ya fue rechazado");
        verify(paymentRepo, never()).save(any());
        verify(chargeRepo, never()).save(any());
    }

    @Test
    void qa04_paymentSpreadsOldestDueFirst() {
        var older = charge("c1", "750.00", Instant.parse("2026-11-10T00:00:00Z"));
        var newer = charge("c2", "750.00", Instant.parse("2026-12-10T00:00:00Z"));
        var p = pending("p1", "A", new BigDecimal("1000.00"), List.of("c2", "c1"));
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p));

        service.reconcile("p1", true, "admin");

        assertThat(older.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(older.getPaidAmount()).isEqualByComparingTo("750.00");
        assertThat(newer.getStatus()).isEqualTo(ChargeStatus.PARTIALLY_PAID);
        assertThat(newer.getPaidAmount()).isEqualByComparingTo("250.00");
        verifyNoInteractions(credits);
    }

    @Test
    void qa03_overpaymentBecomesCredit() {
        var c = charge("c1", "1250.50", Instant.parse("2026-12-10T00:00:00Z"));
        var p = pending("p1", "A", new BigDecimal("1500.00"), List.of("c1"));
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p));

        service.reconcile("p1", true, "admin");

        assertThat(c.getStatus()).isEqualTo(ChargeStatus.PAID);
        verify(credits).addCredit(eqStr("A"), eqStr("A1"), eqStr("A1-1"),
                org.mockito.ArgumentMatchers.argThat(b -> b.compareTo(new BigDecimal("249.50")) == 0));
    }

    @Test
    void bulkReconcileReportsAlreadyReconciledAsErrorRow() {
        var p1 = pending("p1", "A", new BigDecimal("10.00"), List.of());
        var p2 = pending("p2", "A", new BigDecimal("10.00"), List.of());
        p2.setReconciliationStatus(ReconciliationStatus.RECONCILED);
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p1));
        when(paymentRepo.findById("p2")).thenReturn(Optional.of(p2));

        var rows = service.bulkReconcile("A", List.of("p1", "p2"), true, "admin");

        assertThat(rows).extracting(r -> r.status()).containsExactly("OK", "ERROR");
        assertThat(rows.get(1).message()).isEqualTo("El pago ya fue conciliado");
        verify(paymentRepo, never()).save(p2);
    }

    @Test
    void bulkReconcileUnexpectedErrorIsGeneric() {
        when(paymentRepo.findById("px")).thenThrow(new IllegalStateException("mongo internals"));

        var rows = service.bulkReconcile("A", List.of("px"), true, "admin");

        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo("ERROR");
            assertThat(r.message()).doesNotContain("mongo");
        });
    }

    private static String eqStr(String v) {
        return org.mockito.ArgumentMatchers.eq(v);
    }

    // ---------- S1-10 / S1-SEC-04: concurrencia ----------

    @Test
    void concurrentReconcilesOnlyOneWinsOtherIs409() throws Exception {
        charge("c1", "1250.50", Instant.parse("2026-12-10T00:00:00Z"));
        var p = pending("p1", "A", new BigDecimal("1500.00"), List.of("c1"));
        // Ambos hilos leen el pago en PENDING antes de que cualquiera lo reclame
        // (solo en la PRIMERA lectura de cada hilo; el fake de findAndModify también lee).
        var bothRead = new java.util.concurrent.CyclicBarrier(2);
        ThreadLocal<Boolean> firstRead = ThreadLocal.withInitial(() -> true);
        when(paymentRepo.findById("p1")).thenAnswer(inv -> {
            if (Thread.currentThread().getName().startsWith("reconciler-") && firstRead.get()) {
                firstRead.set(false);
                bothRead.await(2, java.util.concurrent.TimeUnit.SECONDS);
            }
            return Optional.of(p);
        });

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2, new java.util.concurrent.ThreadFactory() {
            final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
            public Thread newThread(Runnable r) { return new Thread(r, "reconciler-" + n.incrementAndGet()); }
        });
        try {
            java.util.concurrent.Callable<String> task = () -> {
                try {
                    service.reconcile("p1", true, "admin");
                    return "OK";
                } catch (ResponseStatusException e) {
                    return String.valueOf(e.getStatusCode().value());
                }
            };
            var f1 = pool.submit(task);
            var f2 = pool.submit(task);
            var results = List.of(f1.get(5, java.util.concurrent.TimeUnit.SECONDS),
                    f2.get(5, java.util.concurrent.TimeUnit.SECONDS));

            assertThat(results).containsExactlyInAnyOrder("OK", "409");
            verify(chargeRepo, times(1)).save(any(Charge.class));
            verify(credits, times(1)).addCredit(any(), any(), any(), any());
            assertThat(p.getReconciliationStatus()).isEqualTo(ReconciliationStatus.RECONCILED);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- S1-13: el findAndModify DEBE condicionar por estado (si se quita, esto falla) ----------

    @Test
    void claimQueryRequiresPendingOrNullStatus() {
        var p = pending("p1", "A", new BigDecimal("10.00"), List.of());
        when(paymentRepo.findById("p1")).thenReturn(Optional.of(p));

        service.reconcile("p1", true, "admin");

        var captor = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo).findAndModify(captor.capture(), any(Update.class), any(FindAndModifyOptions.class), eq(Payment.class));
        Document q = captor.getValue().getQueryObject();
        assertThat(q.get("id")).isEqualTo("p1");
        @SuppressWarnings("unchecked")
        List<Document> or = (List<Document>) q.get("$or");
        assertThat(or).isNotNull();
        assertThat(or).extracting(d -> d.containsKey("reconciliationStatus") ? String.valueOf(d.get("reconciliationStatus")) : "<otro>")
                .containsExactlyInAnyOrder("PENDING", "null");
    }
}
