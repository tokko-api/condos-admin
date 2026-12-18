package com.condos.shared.security;

/**
 * S4-02 (SEC-12, parte): decide si la versión de cuenta de un token ({@code ver}) sigue vigente.
 * Un token es válido si su {@code ver} es mayor o igual que el {@code accountVersion} actual de la cuenta;
 * la versión sube al cambiar contraseña o email y al suspender o archivar al usuario.
 */
@FunctionalInterface
public interface AccountVersionChecker {

    /** true si el token de {@code subject} con versión {@code tokenVersion} sigue vigente. */
    boolean isCurrent(String subject, long tokenVersion);
}
