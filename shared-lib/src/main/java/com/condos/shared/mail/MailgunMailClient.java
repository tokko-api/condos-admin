package com.condos.shared.mail;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

/**
 * S12-01: envío por la API HTTP de Mailgun (antes vivía solo en billing-api como {@code MailgunService}).
 * Texto y, si viene, HTML (multipart en Mailgun). Remitente fijo por configuración ({@code MAIL_FROM}).
 * Los errores se reportan sin el cuerpo de la respuesta ni del correo.
 */
public class MailgunMailClient implements MailClient {

    static final String DEFAULT_BASE_URL = "https://api.mailgun.net/v3";
    private static final int TIMEOUT_MS = 10_000;

    private final String apiKey;
    private final String domain;
    private final String from;
    private final String baseUrl;
    private final RestTemplate rest;

    public MailgunMailClient(String apiKey, String domain, String from, String baseUrl) {
        this(apiKey, domain, from, baseUrl, new RestTemplate(timeouts()));
    }

    MailgunMailClient(String apiKey, String domain, String from, String baseUrl, RestTemplate rest) {
        this.apiKey = apiKey;
        this.domain = domain;
        this.from = from;
        this.baseUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.replaceAll("/+$", "");
        this.rest = rest;
    }

    @Override
    public boolean isConfigured() {
        return notBlank(apiKey) && notBlank(domain) && notBlank(from);
    }

    @Override
    public void send(MailMessage m) {
        if (!isConfigured()) {
            throw new MailDeliveryException("El envío de correos no está configurado (falta MAILGUN_API_KEY/MAILGUN_DOMAIN)",
                    true, null);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("api", apiKey);
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("from", from);
        form.add("to", m.to());
        form.add("subject", m.subject());
        form.add("text", m.text());
        if (m.html() != null && !m.html().isBlank()) form.add("html", m.html());

        try {
            rest.exchange(baseUrl + "/" + domain + "/messages", HttpMethod.POST, new HttpEntity<>(form, headers), String.class);
        } catch (HttpStatusCodeException e) {
            throw new MailDeliveryException("Mailgun respondió " + e.getStatusCode().value(), false, null);
        } catch (Exception e) {
            throw new MailDeliveryException("Mailgun no respondió (" + e.getClass().getSimpleName() + ")", false, null);
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        var f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(TIMEOUT_MS);
        f.setReadTimeout(TIMEOUT_MS);
        return f;
    }
}
