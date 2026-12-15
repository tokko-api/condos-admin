package com.condos.billing.time;

import com.condos.billing.model.Charge;
import com.condos.billing.model.ChargeStatus;
import com.condos.billing.service.ChargeStatusPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/** S2-03 (A3/A4): calendario de negocio CDMX y política de estado de cargos. */
class BusinessCalendarTest {

    static final ZoneId MX = ZoneId.of("America/Mexico_City");

    static BusinessCalendar at(String instant) {
        return new BusinessCalendar(Clock.fixed(Instant.parse(instant), MX));
    }

    @Test
    void dueDateIsLocalMidnight() {
        assertThat(at("2027-01-01T00:00:00Z").dueDateFor(YearMonth.of(2027, 2), 10))
                .isEqualTo(Instant.parse("2027-02-10T06:00:00Z"));
    }

    @Test
    void overdueFromNextLocalDay() {
        Instant due = Instant.parse("2027-02-10T06:00:00Z");
        assertThat(at("2027-02-11T05:59:59Z").isOverdue(due)).isFalse();
        assertThat(at("2027-02-11T06:00:00Z").isOverdue(due)).isTrue();
    }

    @Test
    void policyOrder() {
        var cal = at("2027-02-15T12:00:00Z");
        var policy = new ChargeStatusPolicy(cal);
        Charge c = new Charge();
        c.setAmount(new BigDecimal("100.00"));
        c.setPaidAmount(BigDecimal.ZERO);
        c.setDueDate(Instant.parse("2027-02-20T06:00:00Z"));
        assertThat(policy.statusOf(c)).isEqualTo(ChargeStatus.PENDING);
        c.setPaidAmount(new BigDecimal("10.00"));
        assertThat(policy.statusOf(c)).isEqualTo(ChargeStatus.PARTIALLY_PAID);
        c.setDueDate(Instant.parse("2027-02-10T06:00:00Z"));
        assertThat(policy.statusOf(c)).isEqualTo(ChargeStatus.OVERDUE);
        c.setPaidAmount(new BigDecimal("100.00"));
        assertThat(policy.statusOf(c)).isEqualTo(ChargeStatus.PAID);
        c.setStatus(ChargeStatus.CANCELLED);
        assertThat(policy.statusOf(c)).isEqualTo(ChargeStatus.CANCELLED);
    }
}
