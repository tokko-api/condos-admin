package com.condos.auth.dev;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.Date;

/**
 * Cuenta de desarrollo SOLO para el perfil {@code local} (S2-02 / SEC-05).
 * En cualquier otro perfil no se siembra nada: el superadmin se crea con el bootstrap de user-api
 * ({@code BOOTSTRAP_SUPERADMIN_EMAIL}/{@code _PASSWORD}). La contraseña nunca se imprime.
 */
@Component
@Profile("local")
public class DataSeeder implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);

    /** Mismo _id que el perfil sembrado por el DataSeeder local de user-api (antes era un UUID aleatorio). */
    static final String LOCAL_SUPERADMIN_ID = "e0de4c67-c035-4d02-860d-b949da947eb1";

    private final AuthAccountRepository repo;
    private final PasswordEncoder pe;

    public DataSeeder(AuthAccountRepository repo, PasswordEncoder pe) {
        this.repo = repo;
        this.pe = pe;
    }

    @Override
    public void run(String... args) {
        String email = "superadmin@system.local";
        if (repo.findByEmail(email).isEmpty()) {
            var acc = new AuthAccount();
            acc.id = LOCAL_SUPERADMIN_ID;
            acc.email = email;
            acc.passwordHash = pe.encode("changeme");
            acc.accountVersion = 1L;
            acc.createdAt = new Date();
            acc.updatedAt = new Date();

            repo.save(acc);
            log.info("Seeded local SUPERADMIN account (perfil local)");
        }
    }
}
