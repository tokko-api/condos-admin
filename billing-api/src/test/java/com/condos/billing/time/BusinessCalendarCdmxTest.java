package com.condos.billing.time;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.scheduling.support.CronExpression;

import java.time.*;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/** S2-05 (D1, QA-S2-05d…j / QA-17 / QA-20): calendario de negocio en America/Mexico_City. */
class BusinessCalendarCdmxTest {

    static final ZoneId MX = ZoneId.of("America/Mexico_City");

    static BusinessCalendar at(String instant) {
        return new BusinessCalendar(Clock.fixed(Instant.parse(instant), MX));
    }

    static final BusinessCalendar ANY = at("2027-01-01T12:00:00Z");

    /** QA-S2-05d: día 10 de feb-2027 = 06:00Z; vence desde el 11 a las 00:00 CDMX. */
    @Test
    void qa05d_dueDay10Feb2027() {
        Instant due = ANY.dueDateFor(YearMonth.of(2027, 2), 10);
        assertThat(due).isEqualTo(Instant.parse("2027-02-10T06:00:00Z"));
        assertThat(at("2027-02-11T05:59:59Z").isOverdue(due)).isFalse();
        assertThat(at("2027-02-11T06:00:00Z").isOverdue(due)).isTrue();
        assertThat(at("2027-02-10T12:00:00Z").isOverdue(due)).isFalse(); // QA-20: vence hoy → sigue PENDING
    }

    /** QA-S2-05e/f / QA-17: fin de mes y bisiesto. */
    @ParameterizedTest
    @CsvSource({
            "2027-02,31,2027-02-28T06:00:00Z",
            "2028-02,31,2028-02-29T06:00:00Z",
            "2027-04,31,2027-04-30T06:00:00Z",
            "2027-01,31,2027-01-31T06:00:00Z",
            "2027-02,29,2027-02-28T06:00:00Z",
            "2027-02,30,2027-02-28T06:00:00Z",
            "2027-02,1,2027-02-01T06:00:00Z"
    })
    void qa05e_endOfMonth(String period, int day, String expected) {
        assertThat(ANY.dueDateFor(YearMonth.parse(period), day)).isEqualTo(Instant.parse(expected));
    }

    @Test
    void qa05f_day1OverdueFromDay2() {
        Instant due = ANY.dueDateFor(YearMonth.of(2027, 3), 1);
        assertThat(at("2027-03-02T05:59:59Z").isOverdue(due)).isFalse();
        assertThat(at("2027-03-02T06:00:00Z").isOverdue(due)).isTrue();
    }

    /** QA-S2-05g: cambio de año. */
    @Test
    void qa05g_yearChange() {
        Instant due = ANY.dueDateFor(YearMonth.of(2026, 12), 31);
        assertThat(due).isEqualTo(Instant.parse("2026-12-31T06:00:00Z"));
        assertThat(at("2027-01-01T05:00:00Z").isOverdue(due)).isFalse();
        assertThat(at("2027-01-01T06:00:00Z").isOverdue(due)).isTrue();
        assertThat(at("2027-01-01T05:00:00Z").currentPeriod()).isEqualTo(YearMonth.of(2026, 12));
    }

    /** QA-S2-05h: sin saltos de horario (CDMX sin horario de verano desde 2022). */
    @ParameterizedTest
    @CsvSource({"2027-03", "2027-04", "2027-10", "2027-11"})
    void qa05h_noDstJumps(String period) {
        assertThat(ANY.dueDateFor(YearMonth.parse(period), 5).toString()).endsWith("T06:00:00Z");
    }

    /** QA-S2-05i: el resultado no depende de la zona del JVM. */
    @Test
    void qa05i_independentOfJvmZone() {
        TimeZone original = TimeZone.getDefault();
        try {
            for (String tz : new String[]{"Asia/Tokyo", "UTC"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(tz));
                var cal = at("2027-02-11T05:59:59Z");
                assertThat(cal.dueDateFor(YearMonth.of(2027, 2), 10)).isEqualTo(Instant.parse("2027-02-10T06:00:00Z"));
                assertThat(cal.today()).isEqualTo(LocalDate.of(2027, 2, 10));
                assertThat(cal.isOverdue(Instant.parse("2027-02-10T06:00:00Z"))).isFalse();
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }

    /** QA-S2-05j: el cron con zona explícita dispara a las 06:15Z, no a las 00:15Z. */
    @Test
    void qa05j_cronInBusinessZone() {
        var next = CronExpression.parse("0 15 0 * * *")
                .next(ZonedDateTime.ofInstant(Instant.parse("2027-02-10T12:00:00Z"), MX));
        assertThat(next.toInstant()).isEqualTo(Instant.parse("2027-02-11T06:15:00Z"));
    }
}
