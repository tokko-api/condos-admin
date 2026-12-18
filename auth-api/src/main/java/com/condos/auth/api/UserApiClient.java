package com.condos.auth.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

@Component
public class UserApiClient {

    private final WebClient http;
    private final String internalSecret;

    // S2-02 / A5: los internos de user-api viven en la raíz (/internal/users/**), por la red de Docker:
    // user.api.internal-url = http://user-api:8080. El secreto es obligatorio (INTERNAL_AUTH_USER_SECRET).
    public UserApiClient(@Value("${user.api.internal-url}") String baseUrl,
                         @Value("${internal.auth-user.secret:}") String internalSecret,
                         WebClient.Builder builder) {
        this.http = builder.baseUrl(baseUrl).build();
        this.internalSecret = internalSecret;
    }

    /** NUEVO: trae assignments por email (Opción A) */
    public Mono<List<OrgAssignment>> getAssignmentsByEmail(String email) {
        //final String normalized = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        //final String encoded = URLEncoder.encode(normalized, StandardCharsets.UTF_8);

        return http.get()
                .uri(uri -> uri
                        // baseUrl = http://user-api:8080 → /internal/users/by-email/{email}/assignments
                        .path("/internal/users/by-email/{email}/assignments")
                        .build(email))
                .accept(MediaType.APPLICATION_JSON)
                .header("X-Internal-Secret", internalSecret)
                .retrieve()
                // Propaga 4xx con cuerpo para logging
                .onStatus(HttpStatusCode::is4xxClientError, rsp ->
                        rsp.bodyToMono(String.class)
                                .flatMap(body -> Mono.error(new RuntimeException(
                                        "user-api 4xx: " + rsp.statusCode() + " - " + body))))
                .onStatus(HttpStatusCode::is5xxServerError, rsp ->
                        rsp.bodyToMono(String.class)
                                .flatMap(body -> Mono.error(new RuntimeException(
                                        "user-api 5xx: " + rsp.statusCode() + " - " + body))))
                .bodyToFlux(OrgAssignment.class)
                // Reintenta sólo fallas de red o 5xx (no 4xx)
                .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                        .filter(ex -> (ex instanceof WebClientRequestException) ||
                                (ex instanceof WebClientResponseException wre
                                        && wre.getStatusCode().is5xxServerError())))
                .collectList();
    }

    /** Si aún quieres el método por id, déjalo pero reactivo */
    public Mono<List<OrgAssignment>> getAssignmentsByUserId(String userId) {
        return http.get()
                .uri(uri -> uri.path("/internal/users/{id}/assignments").build(userId))
                .accept(MediaType.APPLICATION_JSON)
                .header("X-Internal-Secret", internalSecret)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, rsp ->
                        rsp.bodyToMono(String.class)
                                .flatMap(body -> Mono.error(new RuntimeException(
                                        "user-api 4xx: " + rsp.statusCode() + " - " + body))))
                .onStatus(HttpStatusCode::is5xxServerError, rsp ->
                        rsp.bodyToMono(String.class)
                                .flatMap(body -> Mono.error(new RuntimeException(
                                        "user-api 5xx: " + rsp.statusCode() + " - " + body))))
                .bodyToFlux(OrgAssignment.class)
                .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                        .filter(ex -> (ex instanceof WebClientRequestException) ||
                                (ex instanceof WebClientResponseException wre
                                        && wre.getStatusCode().is5xxServerError())))
                .collectList();
    }

    /**
     * S3-12 (SEC-06): propaga el cambio de email a user-api ({@code PUT /internal/users/{id}/email}). Los 4xx se
     * devuelven como {@link WebClientResponseException} con su estado (409 email en uso, 404, 400).
     */
    public Mono<Void> updateEmail(String userId, String email) {
        return http.put()
                .uri(uri -> uri.path("/internal/users/{id}/email").build(userId))
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Internal-Secret", internalSecret)
                .bodyValue(java.util.Map.of("email", email))
                .retrieve()
                .toBodilessEntity()
                .then();
    }

    /** DTO alineado con el user-api (orgId como String) */
    public record OrgAssignment(String orgId, String role, String status, String orgName) {
        public boolean isActive() { return "ACTIVE".equalsIgnoreCase(status); }
    }
}