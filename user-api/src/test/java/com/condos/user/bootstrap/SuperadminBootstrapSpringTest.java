package com.condos.user.bootstrap;

import com.condos.user.domain.UserProfileRepository;
import com.condos.user.service.AuthApiClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * S2-15: Spring debe poder instanciar SuperadminBootstrap por sí mismo. La clase tiene varios constructores
 * (los de paquete son para tests); sin {@code @Autowired} en el público, user-api no arrancaba en ningún
 * perfil distinto de {@code local}. Lo detectó compose-smoke, no los unitarios: este test lo cubre.
 */
class SuperadminBootstrapSpringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(UserProfileRepository.class, () -> mock(UserProfileRepository.class))
            .withBean(AuthApiClient.class, () -> mock(AuthApiClient.class))
            .withUserConfiguration(SuperadminBootstrap.class);

    @Test
    void springInstanciaElBeanSinVariables() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(SuperadminBootstrap.class);
        });
    }

    @Test
    void springInyectaLasPropiedades() {
        runner.withPropertyValues(
                        "bootstrap.superadmin.email=ops@example.com",
                        "bootstrap.superadmin.adopt-existing=true")
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(SuperadminBootstrap.class));
    }
}
