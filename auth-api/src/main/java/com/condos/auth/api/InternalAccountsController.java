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
    private final com.condos.auth.service.InvitationService invitations;

    @PostMapping("/accounts")
    public Resp create(@RequestBody CreateReq req) {
        return service.create(req); // crea auth_account y devuelve {id, email}
    }

    @GetMapping("/accounts/by-email")
    public Resp byEmail(@RequestParam String email) {
        return service.byEmail(email);
    }

    /** S4-02: user-api revoca las sesiones de un usuario al suspenderlo o archivarlo (solo el par auth↔user). */
    @PostMapping("/accounts/{id}/revoke-sessions")
    public VersionResp revokeSessions(@PathVariable String id) {
        return new VersionResp(service.revokeSessions(id));
    }

    /**
     * S12-03: user-api invita (o reinvita) a una cuenta SIN contraseña: enlace de 72 h por correo. 409 si ya tiene
     * contraseña, 429 si se excede el límite por cuenta. {@code sent=false} si el proveedor de correo falló.
     */
    @PostMapping("/accounts/{id}/invite")
    public com.condos.auth.service.InvitationService.Result invite(@PathVariable String id,
                                                                   @RequestBody(required = false) com.condos.auth.accounts.AuthAccount.Invite ctx) {
        return invitations.invite(id, ctx);
    }

    /** S12-03: estado de acceso de hasta 500 cuentas (ACTIVE / INVITED / INVITE_EXPIRED) para el listado de personas. */
    @PostMapping("/accounts/access-states")
    public java.util.List<com.condos.auth.service.InvitationService.AccessState> accessStates(@RequestBody IdsReq req) {
        if (req == null || req.ids() == null || req.ids().size() > 500) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "invalid request");
        }
        return invitations.states(req.ids());
    }

    // DTOs
    public record IdsReq(java.util.List<String> ids) {}
    public record VersionResp(long version) {}
    public record CreateReq(String email, String password) {}
    public record Resp(String id, String email) {}
}
