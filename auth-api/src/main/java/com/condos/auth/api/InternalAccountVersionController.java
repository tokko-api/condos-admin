package com.condos.auth.api;

import com.condos.auth.service.AccountsService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * S4-02 (SEC-12, parte): versión vigente de una cuenta para que cada servicio verifique el claim {@code ver}
 * de los tokens ({@code RemoteAccountVersionChecker} de shared-lib, con caché de 30 s).
 * Solo red de Docker (Traefik no enruta {@code /internal}); {@code X-Internal-Secret} del par servicio → auth-api.
 * Responde 404 si la cuenta no existe. No expone nada más que el número de versión.
 */
@RestController
@RequiredArgsConstructor
public class InternalAccountVersionController {

    private final AccountsService service;

    @GetMapping("/internal/accounts/{sub}/version")
    public ResponseEntity<InternalAccountsController.VersionResp> version(@PathVariable String sub) {
        return service.currentVersion(sub)
                .map(v -> ResponseEntity.ok(new InternalAccountsController.VersionResp(v)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
