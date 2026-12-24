package com.condos.shared.mail;

/**
 * S12-01: un correo a enviar. {@code html} es opcional (los recordatorios de pago de billing-api son solo texto).
 * {@code template} es el nombre lógico de la plantilla (p. ej. {@code password-reset}); solo sirve para el log.
 */
public record MailMessage(String to, String subject, String text, String html, String template) {
    public MailMessage {
        if (to == null || to.isBlank()) throw new IllegalArgumentException("to is required");
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("subject is required");
        if (text == null) throw new IllegalArgumentException("text is required");
    }

    public static MailMessage plain(String to, String subject, String text) {
        return new MailMessage(to, subject, text, null, "plain");
    }
}
