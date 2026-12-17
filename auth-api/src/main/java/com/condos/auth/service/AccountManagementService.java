package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.api.UserApiClient;
import com.condos.shared.security.ManagementPolicy;
import com.condos.shared.security.PasswordPolicy;
import io.jsonwebtoken.Claims;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.*;

/**
 * S3-12 (SEC-06): cambio de contraseña y email de cuentas.
 * <ul>
 *   <li>Por un tercero ({@code PATCH /auth/users/{id}/password|email}): SUPERADMIN, o quien tenga rango
 *       estrictamente mayor en <b>todas</b> las orgs del objetivo ({@link ManagementPolicy#canManageEverywhere}).
 *       Las asignaciones del objetivo se piden a user-api por la ruta interna; si no responde → 503
 *       (fail-closed). Objetivo inexistente → el mismo 403 (no revela si existe en otra org).</li>
 *   <li>El propio usuario ({@code PATCH /auth/me/password}) con su contraseña actual (401 si no coincide).</li>
 *   <li>Cada cambio sube {@code accountVersion} y queda en {@code account_audit} (sin la contraseña ni el email).</li>
 *   <li>Email: 409 si está en uso; se propaga primero a user-api y solo si acepta se confirma aquí.</li>
 * </ul>
 */
@Service
public class AccountManagementService {

    private static final Logger log = LoggerFactory.getLogger(AccountManagementService.class);
    static final Duration USER_API_TIMEOUT = Duration.ofSeconds(3);
    static final String FORBIDDEN_MSG = "not allowed";

    private final AuthAccountRepository accounts;
    private final PasswordEncoder passwordEncoder;
    private final UserApiClient userApi;
    private final AccountAuditStore audit;
    private final AttemptLimiter ownAttempts;

    @org.springframework.beans.factory.annotation.Autowired
    public AccountManagementService(AuthAccountRepository accounts, PasswordEncoder passwordEncoder,
                                    UserApiClient userApi, AccountAuditStore audit) {
        this(accounts, passwordEncoder, userApi, audit, java.time.Clock.systemUTC());
    }

    AccountManagementService(AuthAccountRepository accounts, PasswordEncoder passwordEncoder,
                             UserApiClient userApi, AccountAuditStore audit, java.time.Clock clock) {
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
        this.userApi = userApi;
        this.audit = audit;
        this.ownAttempts = new AttemptLimiter(clock);
    }

    public void changePasswordOf(Claims actor, String targetId, String newPassword, String requestId) {
        authorize(actor, targetId);
        AuthAccount acc = accounts.findById(targetId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, FORBIDDEN_MSG));
        setPassword(acc, requirePassword(newPassword, acc.email));
        audit.record(actor.getSubject(), targetId, AccountAuditStore.Action.PASSWORD, requestId);
        log.info("Cambio de contraseña: actor={} objetivo={} requestId={}", actor.getSubject(), targetId, requestId);
    }

    public void changeEmailOf(Claims actor, String targetId, String newEmail, String requestId) {
        authorize(actor, targetId);
        String email = requireEmail(newEmail);
        AuthAccount acc = accounts.findById(targetId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, FORBIDDEN_MSG));
        accounts.findByEmail(email).ifPresent(existing -> {
            if (!Objects.equals(existing.id, targetId)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "email already in use");
            }
        });
        // user-api primero: si rechaza, aquí no cambia nada (sin estado a medias).
        try {
            userApi.updateEmail(targetId, email).block(USER_API_TIMEOUT);
        } catch (WebClientResponseException ex) {
            if (ex.getStatusCode().is4xxClientError()) {
                throw new ResponseStatusException(ex.getStatusCode(), "user-api rejected the email change");
            }
            log.error("user-api falló al propagar el email de {}", targetId, ex);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "user-api unavailable");
        } catch (RuntimeException ex) {
            log.error("user-api no respondió al propagar el email de {}", targetId, ex);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "user-api unavailable");
        }
        acc.email = email;
        acc.accountVersion = nextVersion(acc);
        acc.updatedAt = new Date();
        accounts.save(acc);
        audit.record(actor.getSubject(), targetId, AccountAuditStore.Action.EMAIL, requestId);
        log.info("Cambio de email: actor={} objetivo={} requestId={}", actor.getSubject(), targetId, requestId);
    }

    public void changeOwnPassword(Claims actor, String currentPassword, String newPassword, String requestId) {
        String sub = actor.getSubject();
        if (sub != null && ownAttempts.isLimited(sub)) {
            // S3-SEC-04: límite de intentos fallidos sobre la contraseña actual (por usuario).
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Demasiados intentos. Espera unos minutos e inténtalo de nuevo.");
        }
        AuthAccount acc = sub == null ? null : accounts.findById(sub).orElse(null);
        if (acc == null || acc.passwordHash == null || currentPassword == null
                || !passwordEncoder.matches(currentPassword, acc.passwordHash)) {
            if (sub != null) ownAttempts.fail(sub);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid current password");
        }
        String pwd = requirePassword(newPassword, acc.email);
        if (passwordEncoder.matches(pwd, acc.passwordHash)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La contraseña nueva debe ser distinta de la actual.");
        }
        ownAttempts.reset(sub);
        setPassword(acc, pwd);
        audit.record(sub, sub, AccountAuditStore.Action.PASSWORD, requestId);
    }

    /** Regla única de SEC-06 (null-safe, fail-closed). */
    void authorize(Claims actor, String targetId) {
        Map<String, String> actorRoles = actorRoles(actor);
        if (actorRoles.values().stream().anyMatch(ManagementPolicy::isSuperadmin)) return;
        if (targetId == null || actorRoles.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, FORBIDDEN_MSG);
        }
        List<UserApiClient.OrgAssignment> target;
        try {
            target = userApi.getAssignmentsByUserId(targetId).block(USER_API_TIMEOUT);
        } catch (RuntimeException ex) {
            log.error("user-api no respondió al autorizar un cambio de cuenta", ex);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "user-api unavailable");
        }
        List<ManagementPolicy.Assignment> assignments = target == null ? List.of() : target.stream()
                .map(a -> new ManagementPolicy.Assignment(a.orgId(), a.role())).toList();
        if (!ManagementPolicy.canManageEverywhere(actorRoles, assignments)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, FORBIDDEN_MSG);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> actorRoles(Claims actor) {
        Map<String, String> out = new LinkedHashMap<>();
        Object orgs = actor == null ? null : actor.get("orgs");
        if (orgs instanceof Collection<?> col) {
            for (Object o : col) {
                if (o instanceof Map<?, ?> m && m.get("orgId") != null && m.get("role") != null) {
                    out.putIfAbsent(String.valueOf(m.get("orgId")), String.valueOf(m.get("role")));
                }
            }
        }
        return out;
    }

    private void setPassword(AuthAccount acc, String pwd) {
        acc.passwordHash = passwordEncoder.encode(pwd);
        acc.accountVersion = nextVersion(acc);
        acc.updatedAt = new Date();
        accounts.save(acc);
    }

    private static long nextVersion(AuthAccount acc) {
        return acc.accountVersion == null ? 2L : acc.accountVersion + 1;
    }

    /** S3-16 (D9): 10+ caracteres, no común, sin el correo. 400 con el motivo en español. */
    private static String requirePassword(String pwd, String email) {
        PasswordPolicy.violation(pwd, email).ifPresent(msg -> {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
        });
        return pwd.trim();
    }

    /**
     * S3-SEC-04: máximo {@code MAX_FAILS} fallos de la contraseña actual por usuario en {@code WINDOW}; después,
     * 429 hasta que pase la ventana. En memoria (una instancia de auth-api); Traefik limita además por IP.
     */
    static final class AttemptLimiter {
        static final int MAX_FAILS = 5;
        static final Duration WINDOW = Duration.ofMinutes(15);
        private final java.util.concurrent.ConcurrentHashMap<String, java.util.Deque<java.time.Instant>> fails = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.time.Clock clock;

        AttemptLimiter(java.time.Clock clock) { this.clock = clock; }

        boolean isLimited(String key) {
            var q = fails.get(key);
            if (q == null) return false;
            synchronized (q) {
                prune(q);
                return q.size() >= MAX_FAILS;
            }
        }

        void fail(String key) {
            var q = fails.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
            synchronized (q) {
                prune(q);
                q.addLast(clock.instant());
            }
        }

        void reset(String key) { fails.remove(key); }

        private void prune(java.util.Deque<java.time.Instant> q) {
            var limit = clock.instant().minus(WINDOW);
            while (!q.isEmpty() && q.peekFirst().isBefore(limit)) q.pollFirst();
        }
    }

    private static String requireEmail(String email) {
        if (email == null || email.isBlank() || email.length() > 254 || !email.contains("@")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "email required");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
