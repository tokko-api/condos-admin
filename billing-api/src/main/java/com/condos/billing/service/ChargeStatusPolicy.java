package com.condos.billing.service;

import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.time.BusinessCalendar;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * S2-03 (A4): política ÚNICA de estado de un cargo. La usan {@code reconcile} y el job de vencimiento,
 * así el estado es correcto aunque el job no haya corrido. Orden:
 * <ol>
 *   <li>CANCELLED se conserva.</li>
 *   <li>paidAmount ≥ amount → PAID.</li>
 *   <li>vencido (calendario de negocio) → OVERDUE.</li>
 *   <li>paidAmount &gt; 0 → PARTIALLY_PAID.</li>
 *   <li>si no, PENDING.</li>
 * </ol>
 */
@Component
public class ChargeStatusPolicy {

    private final BusinessCalendar calendar;

    public ChargeStatusPolicy(BusinessCalendar calendar) {
        this.calendar = calendar;
    }

    public ChargeStatus statusOf(Charge c) {
        if (c.getStatus() == ChargeStatus.CANCELLED) return ChargeStatus.CANCELLED;
        BigDecimal amount = c.getAmount() != null ? c.getAmount() : BigDecimal.ZERO;
        BigDecimal paid = c.getPaidAmount() != null ? c.getPaidAmount() : BigDecimal.ZERO;
        if (paid.compareTo(amount) >= 0) return ChargeStatus.PAID;
        if (calendar.isOverdue(c.getDueDate())) return ChargeStatus.OVERDUE;
        if (paid.signum() > 0) return ChargeStatus.PARTIALLY_PAID;
        return ChargeStatus.PENDING;
    }
}
