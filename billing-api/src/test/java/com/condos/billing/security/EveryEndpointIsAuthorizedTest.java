package com.condos.billing.security;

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
 * S3-12 (SEC-10): falla si un método público con {@code @*Mapping} de un {@code @RestController} de billing-api no
 * tiene {@code @PreAuthorize}/{@code @PostAuthorize} (en el método o en la clase). Así un endpoint nuevo no
 * puede quedar abierto a cualquier usuario autenticado por olvido.
 */
class EveryEndpointIsAuthorizedTest {

    /** Lista blanca justificada: "Clase#método" → motivo. */
    static final Map<String, String> WHITELIST = Map.of();

    @Test
    void everyMappedMethodHasAuthorization() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> open = new ArrayList<>();
        List<String> whitelistedSeen = new ArrayList<>();
        int endpoints = 0;

        for (BeanDefinition bd : scanner.findCandidateComponents("com.condos.billing")) {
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
        assertThat(endpoints).as("se encontraron endpoints").isGreaterThan(10);
        assertThat(open).as("endpoints sin @PreAuthorize (agrégalo o justifícalo en WHITELIST)").isEmpty();
        assertThat(whitelistedSeen).as("la lista blanca no debe tener entradas obsoletas")
                .containsExactlyInAnyOrderElementsOf(WHITELIST.keySet());
    }
}
