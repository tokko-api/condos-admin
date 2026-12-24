package com.condos.shared.mail;

/**
 * S12-01: cliente de correo compartido (auth-api y billing-api). Implementaciones:
 * {@link MailgunMailClient} (producción) y {@link LogOnlyMailClient} (local/CI: no envía; registra destinatario,
 * plantilla y asunto, nunca el cuerpo, que puede llevar un enlace con token).
 */
public interface MailClient {

    /** ¿Puede enviar? (Mailgun: API key y dominio presentes). */
    boolean isConfigured();

    /** Envía o lanza {@link MailDeliveryException}. Nunca incluye el cuerpo en mensajes de error ni logs. */
    void send(MailMessage message);

    /**
     * Crea el cliente según {@code delivery}: {@code mailgun} (por defecto) o {@code log}. Cualquier otro valor
     * es un error de configuración (falla al arrancar, no se "adivina").
     */
    static MailClient create(String delivery, String apiKey, String domain, String from, String baseUrl) {
        String d = delivery == null || delivery.isBlank() ? "mailgun" : delivery.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (d) {
            case "mailgun" -> new MailgunMailClient(apiKey, domain, from, baseUrl);
            case "log" -> new LogOnlyMailClient();
            default -> throw new IllegalStateException("MAIL_DELIVERY inválido (usa mailgun o log)");
        };
    }
}
