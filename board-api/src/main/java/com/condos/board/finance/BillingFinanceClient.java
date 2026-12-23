package com.condos.board.finance;

import com.condos.board.evidence.CodedException;
import com.condos.shared.dto.FinancialMonth;
import com.condos.shared.security.InternalSecretFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.time.YearMonth;

/**
 * S11-06 (BE-11.6-1): board-api pide a billing-api las cifras del mes por la red interna:
 * {@code GET /internal/billing/boards/{boardId}/financial-month?orgId&period[&fundFrom]} con {@code X-Internal-Secret} del par
 * {@code INTERNAL_BILLING_BOARD_SECRET} (obligatorio, ≥ 24 bytes, sin default). El {@code orgId} es el del documento del
 * board (servidor), nunca del cliente. Fail-closed: si billing no responde → 503 (no se arma un reporte con ceros).
 */
@Slf4j
@Component
public class BillingFinanceClient {

    private final RestClient http;
    private final String secret;

    public BillingFinanceClient(@Value("${billing.api.internal-url:http://billing-api:8080}") String baseUrl,
                                @Value("${internal.billing-board.secret:}") String secret) {
        InternalSecretFilter.requireSecret("INTERNAL_BILLING_BOARD_SECRET", secret, InternalSecretFilter.MIN_SECRET_BYTES);
        var rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(2_000);
        rf.setReadTimeout(10_000);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(rf).build();
        this.secret = secret;
    }

    public FinancialMonth month(String orgId, String boardId, YearMonth period, LocalDate fundFrom) {
        try {
            FinancialMonth out = http.get()
                    .uri(u -> {
                        u.path("/internal/billing/boards/{boardId}/financial-month").queryParam("orgId", orgId)
                                .queryParam("period", period.toString());
                        if (fundFrom != null) u.queryParam("fundFrom", fundFrom.toString());
                        return u.build(boardId);
                    })
                    .header(InternalSecretFilter.HEADER, secret)
                    .retrieve()
                    .body(FinancialMonth.class);
            if (out == null) throw new IllegalStateException("billing-api respondió sin cuerpo");
            return out;
        } catch (HttpClientErrorException.BadRequest ex) {
            throw new CodedException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "Elige un mes de los últimos 24, sin meses futuros.");
        } catch (Exception ex) {
            log.error("Unhandled exception", ex);
            throw new CodedException(HttpStatus.SERVICE_UNAVAILABLE, "FINANCE_UNAVAILABLE",
                    "No pudimos obtener las cifras del condominio. Inténtalo de nuevo.");
        }
    }
}
