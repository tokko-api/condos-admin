package com.condos.billing.service;

import com.condos.billing.model.Payment;
import com.condos.billing.model.PaymentMethod;
import com.condos.billing.model.ReconciliationStatus;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaymentServiceImplTest {

    PaymentRepository paymentRepo;
    ChargeRepository chargeRepo;
    CreditService credits;
    PaymentServiceImpl service;

    @BeforeEach
    void setUp() {
        paymentRepo = mock(PaymentRepository.class);
        chargeRepo = mock(ChargeRepository.class);
        credits = mock(CreditService.class);
        service = new PaymentServiceImpl(paymentRepo, chargeRepo, credits);
        when(paymentRepo.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    static Payment pending(String id, String orgId, BigDecimal amount, List<String> chargeIds) {
        Payment p = Payment.newPayment(orgId, "A1", "A1-1", chargeIds, amount, PaymentMethod.TRANSFER, null);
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
}
