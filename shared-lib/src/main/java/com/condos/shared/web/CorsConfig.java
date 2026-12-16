package com.condos.shared.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * CORS compartido para todos los microservicios.
 * S2-02b (SEC-24): los orígenes salen de {@code APP_CORS_ALLOWED_ORIGINS} (lista separada por comas).
 * Por defecto SOLO {@code https://condosadmin.site} (sin localhost ni http://); para desarrollo local se
 * define la variable, p. ej. {@code http://localhost:8081}. Comodines ({@code *}) y orígenes sin esquema
 * http(s) hacen fallar el arranque. CORS vive en una sola capa (Spring); Traefik de prod no lo duplica.
 */
@Configuration
public class CorsConfig {

    public static final String DEFAULT_ORIGINS = "https://condosadmin.site";

    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${APP_CORS_ALLOWED_ORIGINS:" + DEFAULT_ORIGINS + "}") String allowedOrigins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(parseOrigins(allowedOrigins));

        config.setAllowedMethods(Arrays.asList(
                "GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"
        ));

        config.setAllowedHeaders(Arrays.asList(
                "Authorization",
                "Content-Type",
                "Accept",
                "Origin",
                "X-Requested-With",
                "ngrok-skip-browser-warning"
        ));

        config.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    /** Lista explícita de orígenes; falla al arrancar con comodines o valores sin esquema http(s). */
    public static List<String> parseOrigins(String raw) {
        String value = (raw == null || raw.isBlank()) ? DEFAULT_ORIGINS : raw;
        List<String> origins = Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.endsWith("/") ? s.substring(0, s.length() - 1) : s)
                .distinct()
                .toList();
        for (String o : origins) {
            if (o.contains("*")) {
                throw new IllegalStateException("APP_CORS_ALLOWED_ORIGINS no admite comodines");
            }
            if (!(o.startsWith("https://") || o.startsWith("http://")) || o.substring(o.indexOf("://") + 3).contains("/")) {
                throw new IllegalStateException("APP_CORS_ALLOWED_ORIGINS contiene un origen inválido: " + o);
            }
        }
        return origins;
    }
}
