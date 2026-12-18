package com.condos.shared.security;

import io.jsonwebtoken.JwtException;

/**
 * S4-02: el token es auténtico pero su {@code ver} quedó atrás (sesión revocada) o no se pudo confirmar.
 * Es un {@link JwtException}, así que los filtros JWT existentes lo tratan como token inválido (401).
 */
public class RevokedTokenException extends JwtException {
    public RevokedTokenException(String message) {
        super(message);
    }
}
