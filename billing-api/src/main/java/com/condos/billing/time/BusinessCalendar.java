package com.condos.billing.time;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;

/**
 * S2-03 / S2-05 (A3): calendario de negocio de billing sobre el {@link Clock} de {@code ClockConfig}.
 * Los {@link Instant} se siguen guardando en UTC; la zona solo se usa para calcular fechas de negocio.
 */
@Component
public class BusinessCalendar {

    private final Clock clock;

    public BusinessCalendar(Clock clock) {
        this.clock = clock;
    }

    public ZoneId zone() {
        return clock.getZone();
    }

    public Instant now() {
        return clock.instant();
    }

    /** Fecha local de hoy en la zona de negocio. */
    public LocalDate today() {
        return LocalDate.now(clock);
    }

    public YearMonth currentPeriod() {
        return YearMonth.from(today());
    }

    /** 00:00 de hoy en la zona de negocio. */
    public Instant startOfToday() {
        return startOfDay(today());
    }

    public Instant startOfDay(LocalDate date) {
        return date.atStartOfDay(zone()).toInstant();
    }

    /** Vencimiento de una cuota: día {@code dueDay} del periodo (acotado al fin de mes) a las 00:00 locales. */
    public Instant dueDateFor(YearMonth period, int dueDay) {
        int day = Math.max(1, Math.min(dueDay, period.lengthOfMonth()));
        return startOfDay(period.atDay(day));
    }

    /** Igual que {@link #dueDateFor(YearMonth, int)} con periodo "yyyy-MM". */
    public Instant dueDateFor(String period, int dueDay) {
        return dueDateFor(YearMonth.parse(period), dueDay);
    }

    /**
     * D1: vencido cuando la fecha local de hoy es posterior a la fecha local del vencimiento,
     * es decir {@code dueDate < startOfToday()}. Sirve para regulares (00:00) y extraordinarias.
     */
    public boolean isOverdue(Instant dueDate) {
        return dueDate != null && dueDate.isBefore(startOfToday());
    }
}
