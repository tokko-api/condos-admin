package com.condos.shared.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * S12-01: modo "no enviar" ({@code MAIL_DELIVERY=log}) para el entorno local y el CI. Registra destinatario,
 * plantilla y asunto; <b>nunca</b> el cuerpo ni el enlace (llevan tokens de un solo uso).
 */
public class LogOnlyMailClient implements MailClient {
    private static final Logger log = LoggerFactory.getLogger(LogOnlyMailClient.class);

    @Override
    public boolean isConfigured() {
        return true;
    }

    @Override
    public void send(MailMessage m) {
        log.info("Correo NO enviado (MAIL_DELIVERY=log): plantilla={} para={} asunto=\"{}\"",
                m.template(), m.to(), m.subject());
    }
}
