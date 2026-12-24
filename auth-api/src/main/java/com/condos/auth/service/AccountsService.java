package com.condos.auth.service;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.api.InternalAccountsController.CreateReq;
import com.condos.auth.api.InternalAccountsController.Resp;
import com.condos.auth.accounts.AuthAccountRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class AccountsService {

    private final AuthAccountRepository repo;
    private final PasswordEncoder passwordEncoder;
    private final MongoTemplate mongo;

    public Resp create(CreateReq req) {
        // S12-03: sin contraseña = cuenta invitada (passwordHash null: el login responde 401 hasta que la defina).
        boolean invited = req.password() == null;
        // S3-16 (D9): la política también aplica en el alta (defensa en profundidad; user-api valida antes).
        if (!invited) {
            com.condos.shared.security.PasswordPolicy.violation(req.password(), req.email()).ifPresent(msg -> {
                throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, msg);
            });
        }
        var acc = new AuthAccount();
        acc.id = java.util.UUID.randomUUID().toString();
        acc.email = req.email();
        acc.passwordHash = invited ? null : passwordEncoder.encode(req.password());
        acc.accountVersion = 1L;
        acc.createdAt = new java.util.Date();

        repo.save(acc);
        return new Resp(acc.id, acc.email);
    }

    /**
     * S4-02 (SEC-12, parte): sube {@code accountVersion}; todo token emitido antes deja de servir en ≤ 60 s
     * en todos los servicios. Lo llama user-api al suspender o archivar a un usuario.
     */
    public long revokeSessions(String id) {
        // S4-05: $inc atómico (findAndModify) en lugar de leer-modificar-guardar: dos revocaciones simultáneas
        // nunca colapsan en la misma versión.
        var opts = FindAndModifyOptions.options().returnNew(true);
        var bumped = mongo.findAndModify(query(where("_id").is(id).and("accountVersion").ne(null)),
                new Update().inc("accountVersion", 1L), opts, AuthAccount.class);
        if (bumped == null) {
            // Cuenta heredada sin accountVersion (equivale a 1) → 2, solo si sigue sin valor (también atómico).
            bumped = mongo.findAndModify(query(where("_id").is(id).and("accountVersion").is(null)),
                    new Update().set("accountVersion", 2L), opts, AuthAccount.class);
        }
        if (bumped == null) {
            // Carrera: otro hilo le puso valor entre las dos consultas → se incrementa sobre ese valor.
            bumped = mongo.findAndModify(query(where("_id").is(id).and("accountVersion").ne(null)),
                    new Update().inc("accountVersion", 1L), opts, AuthAccount.class);
        }
        if (bumped == null) throw new ResponseStatusException(NOT_FOUND, "account not found");
        log.info("Sesiones revocadas: cuenta {} pasa a la versión {}", id, bumped.accountVersion);
        return bumped.accountVersion;
    }

    /** S4-02: versión vigente de la cuenta (para el endpoint interno y la verificación local). */
    public java.util.Optional<Long> currentVersion(String id) {
        return repo.findById(id).map(a -> a.accountVersion == null ? 1L : a.accountVersion);
    }

    public Resp byEmail(String email) {
        var acc = repo.findByEmail(email)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "account not found"));
        return new Resp(acc.id, acc.email);
    }
}