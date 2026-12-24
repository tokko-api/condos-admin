package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.mail.AuthMailer;
import com.condos.auth.mail.InviteContext;
import com.condos.auth.tokens.AccountTokenService;
import com.condos.auth.tokens.AccountTokenService.Purpose;
import com.condos.auth.tokens.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * S12-03: invitaciones por correo. La cuenta se crea SIN contraseña; la persona la define con un enlace de un solo uso
 * (72 h). Reenviar invalida el enlace anterior. Una cuenta que ya tiene contraseña no se invita (409).
 */
@Service
public class InvitationService {
    private static final Logger log = LoggerFactory.getLogger(InvitationService.class);

    public static final Duration INVITE_TTL = Duration.ofHours(72);
    static final int MAX_INVITES_PER_HOUR = 5;
    /** Texto de presentación: letras (con acentos), números, espacios y puntuación básica; sin ":" ni "<>" (nada de URLs ni HTML). */
    private static final Pattern DISPLAY = Pattern.compile("[\\p{L}\\p{M}0-9 .,'&()#/°ºª-]{1,120}");

    public record Result(boolean sent, Date invitedAt, Date inviteExpiresAt) {}

    public record AccessState(String id, String accessState, Date invitedAt, Date inviteExpiresAt) {}

    private final AuthAccountRepository accounts;
    private final AccountTokenService tokens;
    private final RateLimiter limiter;
    private final AuthMailer mailer;
    private final Clock clock;
    private final MongoTemplate mongo;

    @org.springframework.beans.factory.annotation.Autowired
    public InvitationService(AuthAccountRepository accounts, AccountTokenService tokens, RateLimiter limiter, AuthMailer mailer,
                             MongoTemplate mongo) {
        this(accounts, tokens, limiter, mailer, mongo, Clock.systemUTC());
    }

    InvitationService(AuthAccountRepository accounts, AccountTokenService tokens, RateLimiter limiter, AuthMailer mailer,
                      MongoTemplate mongo, Clock clock) {
        this.mongo = mongo;
        this.accounts = accounts;
        this.tokens = tokens;
        this.limiter = limiter;
        this.mailer = mailer;
        this.clock = clock;
    }

    /** Invita (o reinvita) a la cuenta {@code accountId}. 404 si no existe, 409 si ya tiene contraseña, 429 si abusa. */
    public Result invite(String accountId, AuthAccount.Invite ctx) {
        AuthAccount acc = accounts.findById(accountId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "account not found"));
        if (acc.passwordHash != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "account already active");
        if (!limiter.tryAcquire("invite:" + accountId, MAX_INVITES_PER_HOUR, Duration.ofHours(1))) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many invitations");
        }
        if (ctx != null) acc.invite = sanitize(ctx);
        return send(acc);
    }

    /** Reenvía con los datos guardados de la última invitación (lo usa "¿Olvidaste tu contraseña?" sin contraseña). */
    Result resendStored(AuthAccount acc) {
        return send(acc);
    }

    private Result send(AuthAccount acc) {
        Date now = Date.from(clock.instant());
        acc.invitedAt = now;
        acc.inviteExpiresAt = Date.from(clock.instant().plus(INVITE_TTL));
        acc.updatedAt = now;
        // Update dirigido y condicionado a "sigue sin contraseña": nunca pisa una contraseña recién definida
        // ni el accountVersion (un save() completo podría regresarlo).
        var upd = new Update().set("invitedAt", acc.invitedAt).set("inviteExpiresAt", acc.inviteExpiresAt)
                .set("updatedAt", now).set("invite", acc.invite);
        if (mongo.updateFirst(Query.query(Criteria.where("_id").is(acc.id).and("passwordHash").is(null)), upd,
                AuthAccount.class).getMatchedCount() == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "account already active");
        }
        String token = tokens.issue(acc.id, Purpose.INVITE, INVITE_TTL);
        AuthAccount.Invite i = acc.invite == null ? new AuthAccount.Invite() : acc.invite;
        try {
            mailer.sendInvite(acc.email, new InviteContext(i.kind, i.fullName, i.orgName, i.boardName, i.unitIdentifier, i.invitedBy, i.role), token);
            log.info("Invitación enviada: cuenta {}", acc.id);
            return new Result(true, acc.invitedAt, acc.inviteExpiresAt);
        } catch (Exception e) {
            // Sin datos del correo ni del enlace: solo la cuenta y el tipo de error.
            log.warn("No se pudo enviar la invitación de la cuenta {}: {}", acc.id, e.getMessage());
            return new Result(false, acc.invitedAt, acc.inviteExpiresAt);
        }
    }

    /** ACTIVE (tiene contraseña) · INVITED (sin contraseña, invitación vigente) · INVITE_EXPIRED (sin contraseña). */
    public List<AccessState> states(Collection<String> ids) {
        Date now = Date.from(clock.instant());
        return accounts.findAllById(ids).stream().map(a -> {
            String st = a.passwordHash != null ? "ACTIVE"
                    : (a.inviteExpiresAt != null && a.inviteExpiresAt.after(now) ? "INVITED" : "INVITE_EXPIRED");
            return new AccessState(a.id, st, a.passwordHash != null ? null : a.invitedAt,
                    a.passwordHash != null ? null : a.inviteExpiresAt);
        }).toList();
    }

    static AuthAccount.Invite sanitize(AuthAccount.Invite in) {
        AuthAccount.Invite o = new AuthAccount.Invite();
        o.kind = "STAFF".equals(in.kind) ? "STAFF" : "RESIDENT";
        o.fullName = display(in.fullName);
        o.orgName = display(in.orgName);
        o.boardName = display(in.boardName);
        o.unitIdentifier = display(in.unitIdentifier);
        o.invitedBy = display(in.invitedBy);
        o.role = in.role != null && in.role.matches("ADMINISTRADOR|SUPERVISOR|OPERATIVO|CONDOMINO") ? in.role : null;
        return o;
    }

    /** Valor de presentación válido o null (se omite del correo): nunca falla la invitación por un nombre raro. */
    static String display(String s) {
        if (s == null) return null;
        String t = s.strip().replaceAll("\\s+", " ");
        return DISPLAY.matcher(t).matches() ? t : null;
    }
}
