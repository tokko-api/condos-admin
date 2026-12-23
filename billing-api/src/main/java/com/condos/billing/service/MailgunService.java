package com.condos.billing.service;

import com.condos.shared.mail.MailClient;
import com.condos.shared.mail.MailDeliveryException;
import com.condos.shared.mail.MailMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Envío de correo de billing-api (recordatorios de pago, RN-PAG-06).
 * S12-01: delega en el cliente compartido de {@code shared-lib} ({@link MailClient}); el comportamiento hacia
 * {@code PaymentReminderService} no cambia: 503 si no está configurado, 502 si el proveedor falla.
 * Con {@code MAIL_DELIVERY=log} (local/CI) no envía: registra destinatario y asunto.
 */
@Service
public class MailgunService {

    private final MailClient client;

    @org.springframework.beans.factory.annotation.Autowired
    public MailgunService(@Value("${mail.delivery:mailgun}") String delivery,
                          @Value("${mailgun.api-key:}") String apiKey,
                          @Value("${mailgun.domain:}") String domain,
                          @Value("${mailgun.mail-from:noreply@lokaly.site}") String mailFrom,
                          @Value("${mailgun.base-url:}") String baseUrl) {
        this(MailClient.create(delivery, apiKey, domain, mailFrom, baseUrl));
    }

    MailgunService(MailClient client) {
        this.client = client;
    }

    public boolean isConfigured() {
        return client.isConfigured();
    }

    public void send(String to, String subject, String text) {
        try {
            client.send(MailMessage.plain(to, subject, text));
        } catch (MailDeliveryException e) {
            if (e.isNotConfigured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No se pudo enviar el correo: " + e.getMessage());
        }
    }
}
