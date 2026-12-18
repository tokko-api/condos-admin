package com.condos.user.service;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Optional;

@Component
public class AuthApiClientImpl implements AuthApiClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final WebClient webClient;
    private final String internalSecret;

    /**
     * S2-02 / A5: los internos de auth-api viven en la raíz {@code /internal/auth/**} y se llaman por la red
     * de Docker ({@code auth.api.internal-url = http://auth-api:8080}). Secreto: {@code INTERNAL_AUTH_USER_SECRET}.
     */
    public AuthApiClientImpl(WebClient.Builder builder,
                             @Value("${auth.api.internal-url}") String baseUrl,
                             @Value("${internal.auth-user.secret:}") String internalSecret) {
        this.webClient = builder.baseUrl(baseUrl).build();
        this.internalSecret = internalSecret;
    }

    @Override
    public String provisionAccount(String email, String rawPassword) {
        record CreateReq(String email, String password) {}
        record Resp(String id, String email) {}

        Resp resp = webClient.post()
                .uri("/internal/auth/accounts")
                .header("X-Internal-Secret", internalSecret)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new CreateReq(email, rawPassword))
                .retrieve()
                .bodyToMono(Resp.class)
                .block(TIMEOUT);

        if (resp == null || resp.id() == null) {
            throw new IllegalStateException("auth_account provisioning failed");
        }
        return resp.id();
    }

    @Override
    public Optional<String> findAccountIdByEmail(String email) {
        return requestAccountId(email)
                .onErrorResume(ex -> Mono.empty())
                .blockOptional(TIMEOUT);
    }

    @Override
    public Optional<String> lookupAccountIdByEmail(String email) {
        // 404 = no existe; cualquier otro error (red, 5xx, 401) se propaga para que el llamador reintente/falle.
        return requestAccountId(email)
                .onErrorResume(WebClientResponseException.class,
                        ex -> ex.getStatusCode().value() == HttpStatus.NOT_FOUND.value() ? Mono.empty() : Mono.error(ex))
                .blockOptional(TIMEOUT);
    }

    @Override
    public void revokeSessions(String accountId) {
        webClient.post()
                .uri(uri -> uri.path("/internal/auth/accounts/{id}/revoke-sessions").build(accountId))
                .header("X-Internal-Secret", internalSecret)
                .retrieve()
                .toBodilessEntity()
                .block(TIMEOUT);
    }

    private Mono<String> requestAccountId(String email) {
        record Resp(String id, String email) {}
        return webClient.get()
                .uri(uri -> uri.path("/internal/auth/accounts/by-email")
                        .queryParam("email", email).build())
                .header("X-Internal-Secret", internalSecret)
                .retrieve()
                .bodyToMono(Resp.class)
                .map(Resp::id);
    }
}
