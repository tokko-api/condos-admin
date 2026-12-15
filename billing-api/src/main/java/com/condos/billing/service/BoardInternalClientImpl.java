package com.condos.billing.service;

import com.condos.shared.security.InternalSecretFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

/** S2-06: llamada interna a board-api por la red de Docker, con timeouts de 3 s. */
@Service
public class BoardInternalClientImpl implements BoardInternalClient {

    private static final int TIMEOUT_MS = 3000;

    private final RestTemplate rest;
    private final String baseUrl;
    private final String secret;

    public BoardInternalClientImpl(@Value("${board.api.internal-url:http://board-api:8080}") String baseUrl,
                                   @Value("${internal.board.secret:}") String secret) {
        // Fail-closed: sin INTERNAL_BOARD_SECRET (>= 24 bytes) billing no arranca.
        InternalSecretFilter.requireSecret("INTERNAL_BOARD_SECRET", secret, InternalSecretFilter.MIN_SECRET_BYTES);
        var f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(TIMEOUT_MS);
        f.setReadTimeout(TIMEOUT_MS);
        this.rest = new RestTemplate(f);
        this.baseUrl = baseUrl;
        this.secret = secret;
    }

    @Override
    public BoardUnits boardUnits(String boardId) {
        String url = UriComponentsBuilder.fromHttpUrl(baseUrl)
                .pathSegment("internal", "boards", boardId, "units").toUriString();
        HttpHeaders h = new HttpHeaders();
        h.set(InternalSecretFilter.HEADER, secret);
        var res = rest.exchange(url, HttpMethod.GET, new HttpEntity<>(h), BoardUnits.class);
        if (res.getBody() == null) throw new IllegalStateException("board-api respondió sin cuerpo");
        return res.getBody();
    }
}
