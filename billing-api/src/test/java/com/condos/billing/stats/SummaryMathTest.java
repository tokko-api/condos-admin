package com.condos.billing.stats;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S5-01: fórmulas del resumen (porcentajes con 1 decimal, 0 sin denominador) y validación de periodo. */
class SummaryMathTest {

    static final YearMonth NOW = YearMonth.of(2026, 12);

    @Test
    void percentHasOneDecimalHalfUp() {
        assertThat(SummaryMath.percent(new BigDecimal("1"), new BigDecimal("3"))).isEqualTo(33.3);
        assertThat(SummaryMath.percent(new BigDecimal("2"), new BigDecimal("3"))).isEqualTo(66.7);
        assertThat(SummaryMath.percent(new BigDecimal("900.00"), new BigDecimal("3600.00"))).isEqualTo(25.0);
        assertThat(SummaryMath.percent(new BigDecimal("3600.00"), new BigDecimal("3600.00"))).isEqualTo(100.0);
    }

    @Test
    void percentIsZeroWithoutDenominator() {
        assertThat(SummaryMath.percent(new BigDecimal("10"), BigDecimal.ZERO)).isZero();
        assertThat(SummaryMath.percent(null, new BigDecimal("10"))).isZero();
        assertThat(SummaryMath.percent(new BigDecimal("10"), null)).isZero();
    }

    @Test
    void missingPeriodIsCurrentMonth() {
        assertThat(SummaryMath.resolvePeriod(null, NOW)).isEqualTo(NOW);
        assertThat(SummaryMath.resolvePeriod(" ", NOW)).isEqualTo(NOW);
        assertThat(SummaryMath.resolvePeriod("2026-01", NOW)).isEqualTo(YearMonth.of(2026, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-13", "2026-00", "2026-1", "26-12", "2026/12", "2026-12-01", "abcd-ef", "2026-12 "})
    void invalidPeriodIs400(String period) {
        assertThatThrownBy(() -> SummaryMath.resolvePeriod(period, NOW))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(400));
    }
}
