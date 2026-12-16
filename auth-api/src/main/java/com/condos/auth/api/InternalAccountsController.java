package com.condos.auth.api;

import com.condos.auth.service.AccountsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * Endpoints internos de auth-api (solo red de Docker).
 * S2-02 / A5: viven en la raíz {@code /internal/auth/**} (fuera del prefijo público {@code /condos/api/auth})
 * y el header {@code X-Internal-Secret} lo valida {@code InternalSecretFilter} ANTES de llegar aquí
 * (comparación en tiempo constante; secreto {@code INTERNAL_AUTH_USER_SECRET}).
 */
@RestController
@RequestMapping("/internal/auth")
@RequiredArgsConstructor
public class InternalAccountsController {

    private final AccountsService service;

    @PostMapping("/accounts")
    public Resp create(@RequestBody CreateReq req) {
        return service.create(req); // crea auth_account y devuelve {id, email}
    }

    @GetMapping("/accounts/by-email")
    public Resp byEmail(@RequestParam String email) {
        return service.byEmail(email);
    }

    // DTOs
    public record CreateReq(String email, String password) {}
    public record Resp(String id, String email) {}
}
