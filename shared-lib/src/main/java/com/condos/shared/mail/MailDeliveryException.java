package com.condos.shared.mail;

/** S12-01: el proveedor no aceptó el correo (o no está configurado). El mensaje nunca lleva el cuerpo del correo. */
public class MailDeliveryException extends RuntimeException {
    private final boolean notConfigured;

    public MailDeliveryException(String message, boolean notConfigured, Throwable cause) {
        super(message, cause);
        this.notConfigured = notConfigured;
    }

    public boolean isNotConfigured() {
        return notConfigured;
    }
}
