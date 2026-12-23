package com.condos.billing.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.ArrayList;
import java.util.List;

@lombok.extern.slf4j.Slf4j
@Service
public class BoardApiClientImpl implements BoardApiClient {

    /** S1-04 (cambio mínimo de SEC-16): timeouts de 3 s para no colgar hilos si board-api no responde. */
    private static final int TIMEOUT_MS = 3000;

    private final RestTemplate rest = new RestTemplate(timeouts());
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${board.api.base-url}")
    private String boardApiBaseUrl;

    @Override
    public List<UnitRef> listActiveUnitIds(String boardId, String bearerToken) {
        String url = UriComponentsBuilder.fromHttpUrl(boardApiBaseUrl)
                .pathSegment("boards", boardId, "units")
                .queryParam("size", 500)
                .queryParam("includeInactive", false)
                .toUriString();

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);

        try {
            var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JsonNode root = mapper.readTree(res.getBody());
            JsonNode content = root.has("content") ? root.get("content") : root;

            List<UnitRef> units = new ArrayList<>();
            if (content.isArray()) {
                for (JsonNode n : content) {
                    units.add(toUnitRef(n));
                }
            }
            return units;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "No se pudo obtener las unidades de board-api para boardId=" + boardId + ": " + e.getMessage());
        }
    }

    @Override
    public UnitRef getUnit(String unitId, String bearerToken) {
        String url = UriComponentsBuilder.fromHttpUrl(boardApiBaseUrl)
                .pathSegment("units", unitId)
                .toUriString();

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);

        try {
            var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JsonNode n = mapper.readTree(res.getBody());
            return toUnitRef(n);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public BoardRef getBoard(String boardId, String bearerToken) {
        String url = UriComponentsBuilder.fromHttpUrl(boardApiBaseUrl)
                .pathSegment("boards", boardId)
                .toUriString();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);
        try {
            var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JsonNode n = mapper.readTree(res.getBody());
            return new BoardRef(text(n, "id"), text(n, "orgId"), text(n, "supervisorUserId"));
        } catch (HttpClientErrorException.Forbidden | HttpClientErrorException.NotFound e) {
            return null;
        } catch (Exception e) {
            warnFailure("GET /boards/{id}", e);
            // Sin token en el mensaje. El llamador niega (fail-closed).
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "board-api no disponible para validar el board");
        }
    }

    @Override
    public List<UnitRef> listMyUnits(String bearerToken) {
        String url = UriComponentsBuilder.fromHttpUrl(boardApiBaseUrl)
                .pathSegment("units", "mine")
                .toUriString();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);
        try {
            var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JsonNode root = mapper.readTree(res.getBody());
            List<UnitRef> units = new ArrayList<>();
            if (root != null && root.isArray()) {
                for (JsonNode n : root) units.add(toUnitRef(n));
            }
            return units;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "board-api no disponible para resolver las unidades del usuario");
        }
    }

    @Override
    public List<BoardListRef> listBoards(String orgId, String bearerToken) {
        String url = UriComponentsBuilder.fromHttpUrl(boardApiBaseUrl)
                .pathSegment("boards")
                .queryParam("orgId", orgId)
                .queryParam("size", 1000)
                .queryParam("includeArchived", true)
                .toUriString();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);
        try {
            var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JsonNode root = mapper.readTree(res.getBody());
            JsonNode content = root != null && root.has("content") ? root.get("content") : root;
            List<BoardListRef> boards = new ArrayList<>();
            if (content != null && content.isArray()) {
                for (JsonNode n : content) {
                    boards.add(new BoardListRef(text(n, "id"), text(n, "orgId"), text(n, "supervisorUserId")));
                }
            }
            return boards;
        } catch (Exception e) {
            warnFailure("GET /boards?orgId", e);
            // Sin token en el mensaje. El llamador niega (fail-closed).
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "board-api no disponible para resolver los condominios de la org");
        }
    }

    private static UnitRef toUnitRef(JsonNode n) {
        // S10-03: residentUserIds (lista); si board-api es previo y no la trae, UnitRef usa residentUserId.
        java.util.List<String> ids = null;
        JsonNode list = n == null ? null : n.get("residentUserIds");
        if (list != null && list.isArray()) {
            ids = new java.util.ArrayList<>();
            for (JsonNode id : list) if (id.isTextual() && !id.asText().isBlank()) ids.add(id.asText());
        }
        return new UnitRef(
                text(n, "id"),
                text(n, "identifier"),
                text(n, "residentUserId"),
                text(n, "boardId"),
                text(n, "orgId"),
                ids);
    }

    private static String text(JsonNode n, String field) {
        return n != null && n.hasNonNull(field) ? n.get(field).asText() : null;
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        var f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(TIMEOUT_MS);
        f.setReadTimeout(TIMEOUT_MS);
        return f;
    }

    /**
     * S7-01 (ARQ-47): log útil cuando board-api falla al resolver el alcance: operación, tipo de error y status
     * HTTP si lo hay. Nunca el token ni la URL completa (lleva ids y parámetros).
     */
    static void warnFailure(String op, Exception e) {
        String status = e instanceof org.springframework.web.client.HttpStatusCodeException h
                ? String.valueOf(h.getStatusCode().value()) : "n/a";
        log.warn("board-api {} falló: {} status={}", op, e.getClass().getSimpleName(), status);
    }
}
