package com.condos.board.files;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * S2-04: la MISMA respuesta (403, mismo cuerpo) para org ajena, regla no cumplida u objeto inexistente:
 * no se revela si una key existe.
 */
public class FileAccessDeniedException extends ResponseStatusException {
    public static final String MESSAGE = "No tienes acceso a este archivo";

    public FileAccessDeniedException() {
        super(HttpStatus.FORBIDDEN, MESSAGE);
    }
}
