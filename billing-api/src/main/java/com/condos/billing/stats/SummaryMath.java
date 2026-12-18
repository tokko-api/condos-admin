package com.condos.billing.stats;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.regex.Pattern;

/** S5-01 (S3-08): fórmulas puras del resumen de cobranza (probadas sin Mongo). */
public final class SummaryMath {

    /** Criterio de Seguridad S3-08: {@code ^\d{4}-(0[1-9]|1[0-2])$}. */
    static final Pattern PERIOD = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");

    private SummaryMath() {}

    /** {@code period} nulo o vacío → mes actual (CDMX); inválido → 400. */
    public static YearMonth resolvePeriod(String period, YearMonth current) {
        if (period == null || period.isBlank()) return current;
        if (!PERIOD.matcher(period).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "period debe tener formato AAAA-MM");
        }
        return YearMonth.parse(period);
    }

    /** {@code part ÷ whole × 100} con 1 decimal (HALF_UP); 0 si el denominador es 0 o negativo. */
    public static double percent(BigDecimal part, BigDecimal whole) {
        if (part == null || whole == null || whole.signum() <= 0) return 0.0;
        return part.multiply(BigDecimal.valueOf(100)).divide(whole, 1, RoundingMode.HALF_UP).doubleValue();
    }
}
