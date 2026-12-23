package com.condos.board.users;

import com.condos.shared.security.InternalSecretFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * S8 (BE-8.7): board-api no conoce nombres (el JWT solo trae {@code sub} y {@code email}). Los pide a user-api por la
 * red interna: {@code GET /internal/users/names?orgId&ids=} con {@code X-Internal-Secret} del par
 * {@code INTERNAL_USER_BOARD_SECRET} (obligatorio, ≥ 24 bytes, sin default). Si user-api no responde, regresa un
 * mapa vacío y el llamador usa su respaldo ("Sin asignar" / "Personal de la administración"): nunca id ni correo.
 */
@Slf4j
@Component
public class UserNamesClient {

    static final int MAX_IDS = 200;
    private final RestClient http;
    private final String secret;

    public UserNamesClient(@Value("${user.api.internal-url:http://user-api:8080}") String baseUrl,
                           @Value("${internal.user-board.secret:}") String secret) {
        InternalSecretFilter.requireSecret("INTERNAL_USER_BOARD_SECRET", secret, InternalSecretFilter.MIN_SECRET_BYTES);
        var rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(2_000);
        rf.setReadTimeout(3_000);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(rf).build();
        this.secret = secret;
    }

    record UserName(String id, String fullName) {}

    /** id → nombre para mostrar, solo de usuarios de {@code orgId}. Nunca lanza. */
    public Map<String, String> names(String orgId, Collection<String> ids) {
        var unique = ids == null ? List.<String>of()
                : ids.stream().filter(Objects::nonNull).filter(s -> !s.isBlank()).distinct().limit(MAX_IDS).toList();
        if (orgId == null || unique.isEmpty()) return Map.of();
        try {
            List<UserName> out = http.get()
                    .uri(u -> u.path("/internal/users/names").queryParam("orgId", orgId)
                            .queryParam("ids", String.join(",", unique)).build())
                    .header(InternalSecretFilter.HEADER, secret)
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<UserName>>() {});
            Map<String, String> map = new HashMap<>();
            if (out != null) out.forEach(n -> { if (n.id() != null && n.fullName() != null) map.put(n.id(), n.fullName()); });
            return map;
        } catch (Exception ex) {
            log.error("Unhandled exception", ex); // degradado: el llamador usa su respaldo
            return Map.of();
        }
    }

    /**
     * S10-03 (ARQ-68): ¿{@code userId} es CONDOMINO de {@code orgId}? ({@code GET /internal/users/condominos}, mismo par
     * de secreto). A diferencia de {@link #names}, si user-api no responde lanza 503 (fail-closed): no se da acceso a
     * una unidad sin validar la cuenta.
     */
    public boolean isCondominoOf(String orgId, String userId) {
        if (orgId == null || userId == null || userId.isBlank()) return false;
        try {
            List<String> out = http.get()
                    .uri(u -> u.path("/internal/users/condominos").queryParam("orgId", orgId)
                            .queryParam("ids", userId).build())
                    .header(InternalSecretFilter.HEADER, secret)
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<String>>() {});
            return out != null && out.contains(userId);
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "No pudimos validar la cuenta. Inténtalo de nuevo.");
        }
    }
}
