package com.condos.billing.jobs;

import com.condos.billing.model.FeeSchedule;
import com.condos.billing.time.BusinessCalendar;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * S3-01 (ARQ-15, D7): ¿la recuperación diaria puede generar el periodo actual de esta cuota?
 * <p>
 * Elegible si el día de hoy (CDMX) es ≤ al día de pago <b>acotado al fin de mes</b>
 * ({@code min(dueDayOfPeriod, lengthOfMonth)}). Así una cuota dada de alta después del día de pago empieza a
 * cobrarse el mes siguiente. La corrida del día 1 siempre es elegible y el botón manual no aplica D7.
 */
@Component
public class GenerationEligibility {

    private final BusinessCalendar calendar;

    public GenerationEligibility(BusinessCalendar calendar) {
        this.calendar = calendar;
    }

    public boolean eligibleForRecovery(FeeSchedule schedule) {
        LocalDate today = calendar.today();
        int effectiveDueDay = Math.max(1, Math.min(schedule.getDueDayOfPeriod(), today.lengthOfMonth()));
        return today.getDayOfMonth() <= effectiveDueDay;
    }
}
