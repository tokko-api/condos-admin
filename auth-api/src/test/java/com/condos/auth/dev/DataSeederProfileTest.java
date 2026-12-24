package com.condos.auth.dev;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S12-05 (SEC-05): la cuenta sembrada {@code superadmin@system.local} existe SOLO con el perfil {@code local}.
 * Si alguien amplía o quita el {@code @Profile}, prod la crearía: esta prueba lo impide (el compose-smoke además
 * comprueba en el stack de prod que el login sembrado responde 401).
 */
class DataSeederProfileTest {

    @Test
    void seederOnlyRunsWithLocalProfile() {
        Profile p = DataSeeder.class.getAnnotation(Profile.class);
        assertThat(p).as("@Profile en DataSeeder").isNotNull();
        assertThat(p.value()).containsExactly("local");
    }
}
