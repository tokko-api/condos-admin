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
 *   <li>S10-01 (ARQ-63): en cada org donde el actor es solo SUPERVISOR (sin ADMINISTRADOR/OPERATIVO) y el objetivo es
 *       CONDOMINO, el objetivo debe tener acceso a una unidad de los condominios que el actor supervisa (resuelto en
 *       board-api con el token del actor, como user-api {@code SupervisorUserScope}); si no → 403; si board-api no
 *       responde → 503 (fail-closed). Sobre staff de su org la regla de rango no cambia.</li>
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
    private final PasswordAttemptStore ownAttempts; // S6-04: persistente en Mongo (antes en memoria)
    private final BoardScopeClient boards; // S10-01: alcance del supervisor
    private final com.condos.auth.tokens.AccountTokenService tokens; // S12-06 (S12-REV-05)

    public AccountManagementService(AuthAccountRepository accounts, PasswordEncoder passwordEncoder,
                                    UserApiClient userApi, AccountAuditStore audit, PasswordAttemptStore ownAttempts,
                                    BoardScopeClient boards, com.condos.auth.tokens.AccountTokenService tokens) {
        this.tokens = tokens;
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
        this.userApi = userApi;
        this.audit = audit;
        this.ownAttempts = ownAttempts;
        this.boards = boards;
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
        if (sub == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid current password");
        // S3-SEC-04 / S6-04 / S6-05: se RESERVA el intento antes de verificar (atómico en Mongo); sin ranura → 429
        // sin llegar a bcrypt, aunque lleguen muchas peticiones en paralelo.
        PasswordAttemptStore.Reservation attempt = ownAttempts.reserve(sub).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Demasiados intentos. Espera unos minutos e inténtalo de nuevo."));
        AuthAccount acc = accounts.findById(sub).orElse(null);
        if (acc == null || acc.passwordHash == null || currentPassword == null
                || !passwordEncoder.matches(currentPassword, acc.passwordHash)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid current password"); // la reserva queda como fallo
        }
        ownAttempts.release(attempt); // la actual es correcta: no cuenta (un 400 por la nueva tampoco)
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
        checkSupervisorScope(actor, targetId, assignments);
    }

    /**
     * S10-01 (ARQ-63): mismo alcance que user-api (S7-05/S7-06): un SUPERVISOR (sin ADMINISTRADOR en esa org, S10-05)
     * solo actúa sobre condóminos con acceso a unidades de SUS condominios. Se resuelve una vez por org.
     */
    void checkSupervisorScope(Claims actor, String targetId, List<ManagementPolicy.Assignment> target) {
        Map<String, Set<String>> rolesByOrg = actorRoleSets(actor);
        Set<String> checkedOrgs = new HashSet<>();
        for (ManagementPolicy.Assignment a : target) {
            if (!ManagementPolicy.CONDOMINO.equalsIgnoreCase(a.role())) continue;
            String org = a.orgId().toLowerCase(Locale.ROOT);
            if (!checkedOrgs.add(org)) continue;
            Set<String> roles = rolesByOrg.getOrDefault(org, Set.of());
            // S10-05 (S10-REV-03): OPERATIVO no da poder sobre condóminos, así que no exime del alcance; solo ADMINISTRADOR.
            boolean scoped = roles.contains(ManagementPolicy.SUPERVISOR) && !roles.contains(ManagementPolicy.ADMINISTRADOR);
            if (!scoped) continue;
            Set<String> residents = boards.residentUserIdsOfSupervisedBoards(a.orgId(), actor.getSubject(), bearer());
            if (residents == null || !residents.contains(targetId)) {
                log.info("Cambio de cuenta denegado: supervisor={} sin alcance sobre el condómino {} (org {})",
                        actor.getSubject(), targetId, a.orgId());
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, FORBIDDEN_MSG);
            }
        }
    }

    /** orgId (minúsculas) → todos los roles del actor en esa org (del JWT validado). */
    static Map<String, Set<String>> actorRoleSets(Claims actor) {
        Map<String, Set<String>> out = new HashMap<>();
        Object orgs = actor == null ? null : actor.get("orgs");
        if (orgs instanceof Collection<?> col) {
            for (Object o : col) {
                if (o instanceof Map<?, ?> m && m.get("orgId") != null && m.get("role") != null) {
                    out.computeIfAbsent(String.valueOf(m.get("orgId")).toLowerCase(Locale.ROOT), k -> new HashSet<>())
                            .add(String.valueOf(m.get("role")).trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    /** Token del propio actor (Authorization de la petición en curso), para llamar a board-api en su nombre. */
    static String bearer() {
        if (!(org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes attrs)) return null;
        String h = attrs.getRequest().getHeader(org.springframework.http.HttpHeaders.AUTHORIZATION);
        return h != null && h.startsWith("Bearer ") ? h.substring(7) : null;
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
        // S12-06 (S12-REV-05): una contraseña nueva (restablecida por un administrador o cambiada por el propio
        // usuario) deja sin efecto los enlaces de recuperación/invitación pendientes.
        tokens.invalidateAll(acc.id);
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

    private static String requireEmail(String email) {
        if (email == null || email.isBlank() || email.length() > 254 || !email.contains("@")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "email required");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
