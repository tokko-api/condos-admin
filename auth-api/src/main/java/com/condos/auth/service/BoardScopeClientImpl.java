package com.condos.auth.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * S10-01 (ARQ-63): cliente de board-api con el bearer del usuario, igual que {@code user-api BoardScopeClientImpl}
 * (S7-05): {@code GET /boards?orgId} (board-api ya filtra a los boards del supervisor; aquí se vuelve a comprobar la
 * org y {@code supervisorUserId == sub}) y {@code GET /boards/{id}/units?includeInactive=true} paginado.
 * Timeouts de 3 s; cualquier falla → 503 con un {@code log.warn} sin token ni URL.
 */
@Service
public class BoardScopeClientImpl implements BoardScopeClient {

    private static final Logger log = LoggerFactory.getLogger(BoardScopeClientImpl.class);
    private static final int TIMEOUT_MS = 3000;
    private static final int PAGE = 500;
    private static final int MAX_PAGES = 20; // 10 000 unidades por board: tope defensivo

    private final RestTemplate rest = new RestTemplate(timeouts());
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;

    public BoardScopeClientImpl(@Value("${board.api.base-url:http://board-api:8080/condos/api/board}") String baseUrl) {
        this.baseUrl = baseUrl;
    }

    @Override
    public Set<String> residentUserIdsOfSupervisedBoards(String orgId, String supervisorId, String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            log.warn("board-api alcance del supervisor (auth-api): sin bearer en la petición");
            throw unavailable();
        }
        Set<String> out = new TreeSet<>();
        for (String boardId : supervisedBoards(orgId, supervisorId, bearerToken)) {
            for (int page = 0; page < MAX_PAGES; page++) {
                String url = UriComponentsBuilder.fromHttpUrl(baseUrl)
                        .pathSegment("boards", boardId, "units")
                        .queryParam("page", page).queryParam("size", PAGE)
                        .queryParam("includeInactive", true)
                        .toUriString();
                JsonNode root = getJson(url, bearerToken, "GET /boards/{id}/units");
                JsonNode content = root != null && root.has("content") ? root.get("content") : root;
                if (content == null || !content.isArray()) throw unavailable();
                for (JsonNode u : content) {
                    if (boardId.equals(text(u, "boardId"))) out.addAll(residents(u));
                }
                if (root.path("last").asBoolean(true) || content.size() < PAGE) break;
            }
        }
        return out;
    }

    /** S10-03: lista {@code residentUserIds}; si no viene (board-api previo), el campo deprecado {@code residentUserId}. */
    static List<String> residents(JsonNode unit) {
        List<String> ids = new ArrayList<>();
        JsonNode list = unit.get("residentUserIds");
        if (list != null && list.isArray()) {
            for (JsonNode id : list) if (id.isTextual() && !id.asText().isBlank()) ids.add(id.asText());
        } else {
            String single = text(unit, "residentUserId");
            if (single != null) ids.add(single);
        }
        return ids;
    }

    private List<String> supervisedBoards(String orgId, String supervisorId, String bearer) {
        String url = UriComponentsBuilder.fromHttpUrl(baseUrl)
                .pathSegment("boards")
                .queryParam("orgId", orgId).queryParam("size", 1000).queryParam("includeArchived", true)
                .toUriString();
        JsonNode root = getJson(url, bearer, "GET /boards?orgId");
        JsonNode content = root != null && root.has("content") ? root.get("content") : root;
        if (content == null || !content.isArray()) throw unavailable();
        List<String> ids = new ArrayList<>();
        for (JsonNode b : content) {
            if (Objects.equals(orgId, text(b, "orgId")) && Objects.equals(supervisorId, text(b, "supervisorUserId"))
                    && text(b, "id") != null) {
                ids.add(text(b, "id"));
            }
        }
        return ids;
    }

    private JsonNode getJson(String url, String bearer, String op) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(bearer);
        try {
            var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(h), String.class);
            return mapper.readTree(res.getBody());
        } catch (Exception e) {
            String status = e instanceof org.springframework.web.client.HttpStatusCodeException x
                    ? String.valueOf(x.getStatusCode().value()) : "n/a";
            log.warn("board-api {} falló al resolver el alcance del supervisor (auth-api): {} status={}",
                    op, e.getClass().getSimpleName(), status);
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "board-api no disponible para resolver los condominios del supervisor");
    }

    private static String text(JsonNode n, String f) {
        return n != null && n.hasNonNull(f) ? n.get(f).asText() : null;
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        var f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(TIMEOUT_MS);
        f.setReadTimeout(TIMEOUT_MS);
        return f;
    }
}
