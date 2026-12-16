package com.condos.billing.config;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/** S2-09 (mutación de QA: ClockConfig → Clock.systemUTC() no se detectaba). */
class ClockConfigTest {

    @Test
    void businessClockUsesConfiguredZone() {
        assertThat(new ClockConfig().businessClock("America/Mexico_City").getZone())
                .isEqualTo(ZoneId.of("America/Mexico_City"));
        assertThat(new ClockConfig().businessClock("Asia/Tokyo").getZone()).isEqualTo(ZoneId.of("Asia/Tokyo"));
    }
}
