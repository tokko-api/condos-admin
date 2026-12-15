package com.condos.user.bootstrap;

import com.condos.user.domain.UserProfile;
import com.condos.user.domain.UserProfileRepository;
import com.condos.user.model.UserRole;
import com.condos.user.model.UserStatus;
import com.condos.user.service.AuthApiClient;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * S2-02 (SEC-05 / ARQ-10): crea UNA sola vez el superadmin de la plataforma a partir de
 * {@code BOOTSTRAP_SUPERADMIN_EMAIL} y {@code BOOTSTRAP_SUPERADMIN_PASSWORD}.
 * <p>
 * Dueño único: user-api (auth-api no tiene bootstrap, así no hay carrera entre servicios).
 * Solo corre al arrancar (nunca por HTTP) y en perfiles distintos de {@code local}.
 * <ol>
 *   <li>Sin variables → no hace nada (INFO).</li>
 *   <li>Contraseña débil (&lt; 12, changeme/change-me, igual al email) → el servicio NO arranca.</li>
 *   <li>Ya existe algún perfil SUPERADMIN → no hace nada (idempotente por rol, no por email).</li>
 *   <li>Busca la cuenta en auth-api; si no existe la provisiona; si existe NO cambia su contraseña.</li>
 *   <li>Crea el perfil con {@code _id = accountId} y una única asignación SUPERADMIN en la org técnica.</li>
 * </ol>
 * Si cae entre 4 y 5, el siguiente arranque encuentra la cuenta y completa el perfil (sin segunda cuenta).
 * Si auth-api no responde en ~60 s, user-api arranca igual y deja {@code log.error}.
 * Nunca se loguea la contraseña; el email va enmascarado.
 */
@Component
@Profile("!local")
public class SuperadminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SuperadminBootstrap.class);

    /** Org técnica de plataforma (no es una org de cliente). */
    public static final ObjectId PLATFORM_ORG_ID = new ObjectId("000000000000000000000000");
    static final int MIN_PASSWORD_LENGTH = 12;
    private static final Set<String> FORBIDDEN = Set.of("changeme", "change-me");

    private final UserProfileRepository repo;
    private final AuthApiClient authApi;
    private final String email;
    private final String password;
    private final long[] backoffMillis;

    public SuperadminBootstrap(UserProfileRepository repo, AuthApiClient authApi,
                               @Value("${bootstrap.superadmin.email:}") String email,
                               @Value("${bootstrap.superadmin.password:}") String password) {
        // backoff acumulado ≈ 62 s
        this(repo, authApi, email, password, new long[]{1_000, 2_000, 4_000, 8_000, 15_000, 15_000, 17_000});
    }

    SuperadminBootstrap(UserProfileRepository repo, AuthApiClient authApi,
                        String email, String password, long[] backoffMillis) {
        this.repo = repo;
        this.authApi = authApi;
        this.email = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        this.password = password == null ? "" : password;
        this.backoffMillis = backoffMillis;
    }

    @Override
    public void run(ApplicationArguments args) {
        bootstrap();
    }

    /** @return true si creó el perfil en esta ejecución. */
    public boolean bootstrap() {
        if (email.isBlank() || password.isEmpty()) {
            log.info("Bootstrap de superadmin: variables BOOTSTRAP_SUPERADMIN_* no definidas; no se hace nada");
            return false;
        }
        validatePassword(email, password);

        if (repo.existsByOrgAssignmentsRole(UserRole.SUPERADMIN)) {
            log.info("Bootstrap de superadmin: ya existe un SUPERADMIN; no se hace nada (solicitado {})", mask(email));
            return false;
        }

        Optional<String> accountId = resolveAccount();
        if (accountId.isEmpty()) {
            return false; // auth-api no disponible: ya se registró log.error
        }

        var profile = repo.findById(accountId.get()).orElseGet(UserProfile::new);
        profile.id = accountId.get();
        profile.email = email;
        if (profile.fullName == null || profile.fullName.isBlank()) profile.fullName = "Platform Super Admin";
        var a = new UserProfile.OrgAssignment();
        a.orgId = PLATFORM_ORG_ID;
        a.role = UserRole.SUPERADMIN;
        a.status = UserStatus.ACTIVE;
        profile.orgAssignments.clear();
        profile.orgAssignments.add(a);
        repo.save(profile);
        log.info("Bootstrap de superadmin: perfil SUPERADMIN creado para {}", mask(email));
        return true;
    }

    private Optional<String> resolveAccount() {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= backoffMillis.length; attempt++) {
            try {
                Optional<String> existing = authApi.lookupAccountIdByEmail(email);
                if (existing.isPresent()) {
                    log.info("Bootstrap de superadmin: la cuenta ya existe en auth-api; no se cambia su contraseña");
                    return existing;
                }
                return Optional.of(authApi.provisionAccount(email, password));
            } catch (RuntimeException ex) {
                last = ex;
                if (attempt < backoffMillis.length) {
                    log.warn("Bootstrap de superadmin: auth-api no disponible (intento {}), reintentando", attempt + 1);
                    sleep(backoffMillis[attempt]);
                }
            }
        }
        // Sin el valor de la contraseña en el mensaje ni en la excepción (la excepción es del cliente HTTP).
        log.error("Bootstrap de superadmin: auth-api no respondió; user-api arranca sin crear el superadmin "
                + "(se reintentará en el próximo arranque): {}", last == null ? "" : last.getClass().getSimpleName());
        return Optional.empty();
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /** Falla el arranque con un mensaje claro que NO incluye el valor. */
    static void validatePassword(String email, String password) {
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException("BOOTSTRAP_SUPERADMIN_PASSWORD debe tener al menos "
                    + MIN_PASSWORD_LENGTH + " caracteres");
        }
        if (FORBIDDEN.contains(password.trim().toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException("BOOTSTRAP_SUPERADMIN_PASSWORD es un valor por defecto conocido");
        }
        if (password.trim().equalsIgnoreCase(email)) {
            throw new IllegalStateException("BOOTSTRAP_SUPERADMIN_PASSWORD no puede ser igual al email");
        }
    }

    /** {@code jorge@dominio.mx} → {@code j***@dominio.mx}. */
    static String mask(String email) {
        if (email == null || email.isBlank()) return "<vacío>";
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.charAt(0) + "***" + email.substring(at);
    }
}
