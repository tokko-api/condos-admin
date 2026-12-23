package com.condos.board.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PostAuthorize;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S3-12 (SEC-10): falla si un método público con {@code @*Mapping} de un {@code @RestController} de board-api no
 * tiene {@code @PreAuthorize}/{@code @PostAuthorize} (en el método o en la clase). Así un endpoint nuevo no
 * puede quedar abierto a cualquier usuario autenticado por olvido (ReportsController y TaskStatsController
 * no tenían ninguno).
 */
class EveryEndpointIsAuthorizedTest {

    /** Lista blanca justificada: "Clase#método" → motivo. */
    static final Map<String, String> WHITELIST = Map.of(
            "UnitController#mine", "solo devuelve las unidades del propio usuario (sub del JWT); sin parámetros de org",
            "ReservationController#mine", "solo devuelve las reservas del propio usuario (sub del JWT)",
            "InternalUnitsController#units", "/internal/**: Traefik no lo enruta y InternalSecretFilter exige X-Internal-Secret"
    );

    @Test
    void everyMappedMethodHasAuthorization() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> open = new ArrayList<>();
        List<String> whitelistedSeen = new ArrayList<>();
        int endpoints = 0;

        for (BeanDefinition bd : scanner.findCandidateComponents("com.condos.board")) {
            Class<?> type = Class.forName(bd.getBeanClassName());
            boolean classLevel = type.isAnnotationPresent(PreAuthorize.class);
            for (Method m : type.getDeclaredMethods()) {
                if (!Modifier.isPublic(m.getModifiers())) continue;
                if (!AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class)) continue;
                endpoints++;
                String key = type.getSimpleName() + "#" + m.getName();
                boolean authorized = classLevel || m.isAnnotationPresent(PreAuthorize.class)
                        || m.isAnnotationPresent(PostAuthorize.class);
                if (authorized) continue;
                if (WHITELIST.containsKey(key)) {
                    whitelistedSeen.add(key);
                } else {
                    open.add(key);
                }
            }
        }
        assertThat(endpoints).as("se encontraron endpoints").isGreaterThan(20);
        assertThat(open).as("endpoints sin @PreAuthorize (agrégalo o justifícalo en WHITELIST)").isEmpty();
        assertThat(whitelistedSeen).as("la lista blanca no debe tener entradas obsoletas")
                .containsExactlyInAnyOrderElementsOf(WHITELIST.keySet());
    }

    /** QA-S3-12a (mutación): los 9 endpoints de reportes y estadísticas usan la regla única de staff. */
    @Test
    void reportsAndTaskStatsRequireStaffOfTheOrg() {
        String expected = "@jwtAuth.isSuperadmin(authentication) or @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR'})";
        int n = 0;
        for (Class<?> c : List.of(com.condos.board.api.ReportsController.class, com.condos.board.api.TaskStatsController.class)) {
            for (Method m : c.getDeclaredMethods()) {
                if (!AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class)) continue;
                n++;
                PreAuthorize pre = m.getAnnotation(PreAuthorize.class);
                assertThat(pre).as(c.getSimpleName() + "#" + m.getName()).isNotNull();
                assertThat(pre.value()).isEqualTo(expected);
            }
        }
        assertThat(n).isEqualTo(7); // S11-05 (ARQ-62): sin /export/xlsx ni /export/pdf
    }
}
