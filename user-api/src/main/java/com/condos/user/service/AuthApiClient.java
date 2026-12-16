package com.condos.user.service;

import java.util.Optional;

public interface AuthApiClient {
    // devuelve el accountId o lanza excepción si falla
    String provisionAccount(String email, String rawPassword);

    /** Busca la cuenta; cualquier error se trata como "no existe" (uso histórico de UserService). */
    Optional<String> findAccountIdByEmail(String email);

    /**
     * S2-02: igual que {@link #findAccountIdByEmail} pero distingue "no existe" (404 → vacío) de
     * "auth-api no disponible" (lanza excepción). Lo usa el bootstrap del superadmin para no crear
     * una segunda cuenta cuando auth-api está caído.
     */
    Optional<String> lookupAccountIdByEmail(String email);
}
