package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.shared.security.AccountVersionChecker;
import org.springframework.stereotype.Component;

/**
 * S4-02: en auth-api la versión se lee directo de {@code auth_accounts} (modo {@code local} de JwtService),
 * sin caché: un token viejo deja de servir aquí de inmediato.
 */
@Component
public class LocalAccountVersionChecker implements AccountVersionChecker {

    private final AuthAccountRepository repo;

    public LocalAccountVersionChecker(AuthAccountRepository repo) {
        this.repo = repo;
    }

    @Override
    public boolean isCurrent(String subject, long tokenVersion) {
        if (subject == null || subject.isBlank()) return false;
        return repo.findById(subject)
                .map(a -> tokenVersion >= (a.accountVersion == null ? 1L : a.accountVersion))
                .orElse(false);
    }
}
