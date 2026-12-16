package com.condos.billing.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.ZoneId;

/**
 * S2-03 / S2-05 (A3): reloj de negocio único de billing. Zona de México por defecto
 * ({@code app.business-zone}). Se usa {@link ZoneId} (tzdata), nunca un offset fijo ni la zona del JVM.
 * Es el ÚNICO lugar de billing-api/src/main donde se toma la hora del sistema.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock businessClock(@Value("${app.business-zone:America/Mexico_City}") String zone) {
        return Clock.system(ZoneId.of(zone));
    }
}
