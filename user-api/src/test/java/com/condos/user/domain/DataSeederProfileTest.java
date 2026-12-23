package com.condos.user.domain;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;

import static org.assertj.core.api.Assertions.assertThat;

/** S12-05 (SEC-05): el perfil sembrado del superadmin de desarrollo existe SOLO con el perfil {@code local}. */
class DataSeederProfileTest {

    @Test
    void seederOnlyRunsWithLocalProfile() {
        Profile p = DataSeeder.class.getAnnotation(Profile.class);
        assertThat(p).as("@Profile en DataSeeder").isNotNull();
        assertThat(p.value()).containsExactly("local");
    }
}
