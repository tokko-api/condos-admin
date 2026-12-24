package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.mail.AuthMailer;
import com.condos.auth.tokens.AccountTokenService;
import com.condos.auth.tokens.AccountTokenService.Purpose;
import com.condos.auth.tokens.AccountTokenService.TokenDoc;
import com.condos.auth.tokens.RateLimiter;
import com.condos.shared.security.PasswordPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * S12-02 (y aceptación de S12-03): "¿Olvidaste tu contraseña?", verificar el enlace, restablecer y aceptar la invitación.
 * <ul>
 *   <li><b>forgot</b>: siempre la misma respuesta (202) exista o no el correo; el trabajo (buscar la cuenta, emitir el
 *       token y enviar) se hace en segundo plano para que el tiempo de respuesta tampoco lo revele. Cuenta con invitación
 *       pendiente → se reenvía la invitación en lugar del enlace de recuperación. Límite por IP y por correo (429).</li>
 *   <li><b>reset</b>: token de un solo uso, política de contraseña (incluida "no contiene el correo") validada ANTES de
 *       consumir el token, sube {@code accountVersion} (cierra todas las sesiones) e invalida todos los tokens.</li>
 *   <li>Vencido, usado, inexistente o mal formado → el mismo 410 (sin distinguir).</li>
 * </ul>
 * Nunca se loguea el correo completo, el token ni la contraseña.
 */
@Service
public class PasswordRecoveryService {
    private static final Logger log = LoggerFactory.getLogger(PasswordRecoveryService.class);

    public static final Duration RESET_TTL = Duration.ofMinutes(60);
    static final Duration WINDOW = Duration.ofMinutes(15);
    static final int FORGOT_PER_IP = 10;
    static final int FORGOT_PER_EMAIL = 3;
    static final int TOKEN_PER_IP = 30;
    static final int PRIVACY_VERSION_MAX = 64;

    private final AuthAccountRepository accounts;
    private final AccountTokenService tokens;
    private final RateLimiter limiter;
    private final AuthMailer mailer;
    private final InvitationService invitations;
    private final AccountsService accountsService;
    private final PasswordAttemptStore attempts;
    private final AccountAuditStore audit;
    private final PasswordEncoder encoder;
    private final Executor executor;
    private final MongoTemplate mongo;

    public PasswordRecoveryService(AuthAccountRepository accounts, AccountTokenService tokens, RateLimiter limiter,
                                   AuthMailer mailer, InvitationService invitations, AccountsService accountsService,
                                   PasswordAttemptStore attempts, AccountAuditStore audit, PasswordEncoder encoder,
                                   @Qualifier("mailExecutor") Executor executor, MongoTemplate mongo) {
        this.mongo = mongo;
        this.accounts = accounts;
        this.tokens = tokens;
        this.limiter = limiter;
        this.mailer = mailer;
        this.invitations = invitations;
        this.accountsService = accountsService;
        this.attempts = attempts;
        this.audit = audit;
        this.encoder = encoder;
        this.executor = executor;
    }

    public void forgot(String rawEmail, String ip) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        limit("forgot-ip:" + ip, FORGOT_PER_IP);
        if (email.isEmpty() || email.length() > 254 || !email.contains("@")) return; // misma respuesta
        if (!limiter.tryAcquire(RateLimiter.hashed("forgot-email", email), FORGOT_PER_EMAIL, WINDOW)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many requests");
        }
        try {
            executor.execute(() -> processForgot(email));
        } catch (RejectedExecutionException e) {
            log.warn("Cola de correos llena: se descarta una solicitud de recuperación");
        }
    }

    void processForgot(String email) {
        try {
            AuthAccount acc = accounts.findByEmail(email).orElse(null);
            if (acc == null) return;
            if (acc.passwordHash == null) {
                if (acc.invitedAt != null) invitations.resendStored(acc); // decisión: reenvía la invitación
                return;
            }
            String token = tokens.issue(acc.id, Purpose.RESET, RESET_TTL);
            mailer.sendPasswordReset(acc.email, null, token);
            log.info("Enlace de recuperación enviado: cuenta {}", acc.id);
        } catch (Exception e) {
            log.error("Unhandled exception al procesar una solicitud de recuperación ({})", e.getClass().getSimpleName(), e);
        }
    }

    /** Datos para mostrar en la pantalla del enlace (sin consumirlo). Correo SIEMPRE enmascarado. */
    public Map<String, Object> check(String token, String purposeRaw, String ip) {
        limit("token-ip:" + ip, TOKEN_PER_IP);
        Purpose purpose = purpose(purposeRaw);
        TokenDoc t = tokens.peek(token, purpose).orElseThrow(PasswordRecoveryService::gone);
        AuthAccount acc = accounts.findById(t.accountId()).orElseThrow(PasswordRecoveryService::gone);
        if (purpose == Purpose.INVITE && acc.passwordHash != null) throw gone();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("emailMasked", mask(acc.email));
        out.put("expiresAt", t.expiresAt());
        if (purpose == Purpose.INVITE && acc.invite != null) {
            out.put("kind", acc.invite.kind);
            out.put("orgName", acc.invite.orgName);
            out.put("boardName", acc.invite.boardName);
            out.put("unitIdentifier", acc.invite.unitIdentifier);
            out.put("invitedBy", acc.invite.invitedBy);
        }
        return out;
    }

    public void reset(String token, String newPassword, String ip) {
        limit("token-ip:" + ip, TOKEN_PER_IP);
        AuthAccount acc = validFor(token, Purpose.RESET, newPassword);
        tokens.consume(token, Purpose.RESET).orElseThrow(PasswordRecoveryService::gone);
        setPassword(acc, newPassword, new Update());
        accountsService.revokeSessions(acc.id);
        audit.record(acc.id, acc.id, AccountAuditStore.Action.PASSWORD_RESET, UUID.randomUUID().toString());
        log.info("Contraseña restablecida con enlace: cuenta {}", acc.id);
    }

    public String acceptInvite(String token, String newPassword, String privacyVersion, String ip) {
        limit("token-ip:" + ip, TOKEN_PER_IP);
        if (privacyVersion == null || privacyVersion.isBlank() || privacyVersion.length() > PRIVACY_VERSION_MAX
                || !privacyVersion.matches("[A-Za-z0-9._-]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "privacy acceptance required");
        }
        // S12-06 (S12-REV-02): solo se acepta la versión vigente del aviso (la del servidor).
        if (!com.condos.shared.security.PrivacyNotice.CURRENT_VERSION.equals(privacyVersion)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "privacy version outdated");
        }
        AuthAccount acc = validFor(token, Purpose.INVITE, newPassword);
        if (acc.passwordHash != null) throw gone();
        tokens.consume(token, Purpose.INVITE).orElseThrow(PasswordRecoveryService::gone);
        setPassword(acc, newPassword, new Update().set("privacyAcceptedVersion", privacyVersion)
                .set("privacyAcceptedAt", new Date()));
        audit.record(acc.id, acc.id, AccountAuditStore.Action.INVITE_ACCEPTED, UUID.randomUUID().toString());
        log.info("Invitación aceptada: cuenta {}", acc.id);
        return acc.email;
    }

    /** Token vigente + política de contraseña ANTES de consumirlo (un 400 no quema el enlace). */
    private AuthAccount validFor(String token, Purpose purpose, String newPassword) {
        TokenDoc t = tokens.peek(token, purpose).orElseThrow(PasswordRecoveryService::gone);
        AuthAccount acc = accounts.findById(t.accountId()).orElseThrow(PasswordRecoveryService::gone);
        PasswordPolicy.violation(newPassword, acc.email).ifPresent(msg -> {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
        });
        return acc;
    }

    /** Update dirigido (nunca un save() completo, que podría regresar el accountVersion de una revocación concurrente). */
    private void setPassword(AuthAccount acc, String newPassword, Update extra) {
        Update u = extra.set("passwordHash", encoder.encode(newPassword)).set("updatedAt", new Date())
                .unset("invitedAt").unset("inviteExpiresAt");
        mongo.updateFirst(Query.query(Criteria.where("_id").is(acc.id)), u, AuthAccount.class);
        tokens.invalidateAll(acc.id);
        attempts.reset(acc.id);
    }

    private void limit(String key, int max) {
        if (!limiter.tryAcquire(key, max, WINDOW)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many requests");
        }
    }

    private static Purpose purpose(String raw) {
        if ("INVITE".equals(raw)) return Purpose.INVITE;
        if (raw == null || "RESET".equals(raw)) return Purpose.RESET;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid purpose");
    }

    private static ResponseStatusException gone() {
        return new ResponseStatusException(HttpStatus.GONE, "link not valid");
    }

    /** {@code jorge@gmail.com} → {@code j***@gmail.com}. */
    static String mask(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.charAt(0) + "***" + email.substring(at);
    }
}
