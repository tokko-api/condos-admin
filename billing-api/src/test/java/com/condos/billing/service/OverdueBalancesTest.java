package com.condos.billing.service;

import com.condos.billing.model.*;
import com.condos.billing.repository.ChargeRepository;
import com.condos.billing.repository.ExpenseRepository;
import com.condos.billing.repository.PaymentRepository;
import com.condos.billing.stats.BillingStatsService;
import com.condos.billing.time.BusinessCalendar;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** S2-05 / QA-S2-05o: un cargo OVERDUE sigue contando como saldo pendiente (estado de cuenta y cobranza). */
class OverdueBalancesTest {

    static final BusinessCalendar CAL = new BusinessCalendar(
            Clock.fixed(Instant.parse("2027-02-15T18:00:00Z"), ZoneId.of("America/Mexico_City")));

    static Charge charge(ChargeStatus status, String amount, String paid) {
        Charge c = Charge.newCharge("A", "B", "U", "fs", ChargeType.REGULAR, "Cuota", new BigDecimal(amount),
                "2027-02", Instant.parse("2027-02-10T06:00:00Z"), null, Instant.EPOCH);
        c.setStatus(status);
        c.setPaidAmount(new BigDecimal(paid));
        return c;
    }

    @Test
    void statementBalanceIsTheSameBeforeAndAfterOverdue() {
        ChargeRepository charges = mock(ChargeRepository.class);
        PaymentRepository payments = mock(PaymentRepository.class);
        CreditService credits = mock(CreditService.class);
        when(credits.getBalance(anyString())).thenReturn(BigDecimal.ZERO);
        when(payments.findByOrgIdAndUnitId(anyString(), anyString(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));
        var svc = new AccountStatementService(charges, payments, credits);

        when(charges.findByOrgIdAndUnitId(anyString(), anyString(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(charge(ChargeStatus.PENDING, "500.00", "0"))));
        BigDecimal before = svc.forUnit("A", "U").balance();
        when(charges.findByOrgIdAndUnitId(anyString(), anyString(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(charge(ChargeStatus.OVERDUE, "500.00", "0"))));
        BigDecimal after = svc.forUnit("A", "U").balance();

        assertThat(after).isEqualByComparingTo(before).isEqualByComparingTo("500.00");
    }

    @Test
    void collectionCountsOverdueAsBilledAndUsesBusinessPeriod() {
        ChargeRepository charges = mock(ChargeRepository.class);
        var stats = new BillingStatsService(charges, mock(ExpenseRepository.class), CAL);
        when(charges.findByOrgIdAndPeriod("A", "2027-02")).thenReturn(List.of(
                charge(ChargeStatus.OVERDUE, "100.00", "40.00"),
                charge(ChargeStatus.PAID, "100.00", "100.00"),
                charge(ChargeStatus.CANCELLED, "100.00", "0")));
        var rows = stats.collectionByBoard("A", null);
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.billed()).isEqualByComparingTo("200.00");
            assertThat(r.collected()).isEqualByComparingTo("140.00");
        });
    }
}
