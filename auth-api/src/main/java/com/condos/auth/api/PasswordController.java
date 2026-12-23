package com.condos.auth.api;

import com.condos.auth.service.PasswordRecoveryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * S12-02/03: endpoints PÚBLICOS (sin sesión) para recuperar la contraseña y aceptar invitaciones.
 * El token viaja solo en el cuerpo (nunca en la URL). Límites por IP con la IP que pone Traefik en {@code X-Real-Ip}.
 */
@RestController
@RequestMapping("/condos/api/auth/password")
public class PasswordController {

    private final PasswordRecoveryService service;

    public PasswordController(PasswordRecoveryService service) {
        this.service = service;
    }

    public record ForgotReq(String email) {}
    public record CheckReq(String token, String purpose) {}
    public record ResetReq(String token, String newPassword) {}
    public record AcceptReq(String token, String newPassword, String privacyVersion) {}
    public record AcceptRes(String email) {}

    /** Siempre 202 (exista o no el correo); 429 si se excede el límite por IP o por correo. */
    @PostMapping("/forgot")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void forgot(@RequestBody(required = false) ForgotReq req, HttpServletRequest http) {
        service.forgot(req == null ? null : req.email(), clientIp(http));
    }

    /** 200 con el correo enmascarado (y datos de la invitación) · 410 si el enlace no sirve. */
    @PostMapping("/token/check")
    public Map<String, Object> check(@RequestBody(required = false) CheckReq req, HttpServletRequest http) {
        return service.check(req == null ? null : req.token(), req == null ? null : req.purpose(), clientIp(http));
    }

    /** 204 · 400 política · 410 enlace no válido · 429. */
    @PostMapping("/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reset(@RequestBody(required = false) ResetReq req, HttpServletRequest http) {
        service.reset(req == null ? null : req.token(), req == null ? null : req.newPassword(), clientIp(http));
    }

    /** 200 {email} · 400 política o sin aceptar el aviso · 410 · 429. */
    @PostMapping("/invite/accept")
    public AcceptRes accept(@RequestBody(required = false) AcceptReq req, HttpServletRequest http) {
        return new AcceptRes(service.acceptInvite(req == null ? null : req.token(), req == null ? null : req.newPassword(),
                req == null ? null : req.privacyVersion(), clientIp(http)));
    }

    /** Traefik sobrescribe {@code X-Real-Ip} con la IP del cliente; sin él (red interna/pruebas), la del socket. */
    static String clientIp(HttpServletRequest http) {
        String h = http.getHeader("X-Real-Ip");
        if (h != null && h.matches("[0-9A-Fa-f:.]{2,45}")) return h;
        return http.getRemoteAddr();
    }
}
