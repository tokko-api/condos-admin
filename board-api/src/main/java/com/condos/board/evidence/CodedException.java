package com.condos.board.evidence;

import org.springframework.http.HttpStatus;

/** S8-01: error de negocio con {@code code} estable para el FE (400 REASON_REQUIRED, 409 TASK_CLOSED, …). */
public class CodedException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public CodedException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
}
