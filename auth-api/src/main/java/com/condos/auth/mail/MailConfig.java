package com.condos.auth.mail;

import com.condos.shared.mail.MailClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** S12-01: cliente de correo compartido para auth-api (Mailgun en prod; {@code MAIL_DELIVERY=log} en local/CI). */
@Configuration
public class MailConfig {
    private static final Logger log = LoggerFactory.getLogger(MailConfig.class);

    @Bean
    MailClient mailClient(@Value("${mail.delivery:mailgun}") String delivery,
                          @Value("${mailgun.api-key:}") String apiKey,
                          @Value("${mailgun.domain:}") String domain,
                          @Value("${mailgun.mail-from:}") String from,
                          @Value("${mailgun.base-url:}") String baseUrl,
                          Environment env) {
        MailClient c = MailClient.create(delivery, apiKey, domain, from, baseUrl);
        if (!c.isConfigured()) {
            if (env.acceptsProfiles(Profiles.of("prod"))) {
                // Fail-closed: en prod sin Mailgun nadie podría recuperar su contraseña ni recibir invitaciones.
                throw new IllegalStateException("Correo sin configurar en prod (MAILGUN_API_KEY, MAILGUN_DOMAIN, MAIL_FROM)");
            }
            log.warn("Correo sin configurar (MAILGUN_API_KEY/MAILGUN_DOMAIN/MAIL_FROM): los envíos fallarán; usa MAIL_DELIVERY=log en local");
        }
        return c;
    }
}
