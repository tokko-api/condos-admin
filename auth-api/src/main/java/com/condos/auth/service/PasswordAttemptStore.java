package com.condos.auth.service;

import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Date;

/**
 * S6-04 (ARQ-32): límite de fallos de la contraseña actual en {@code PATCH /auth/me/password}, <b>persistente</b>:
 * máximo {@link #MAX_FAILS} fallos por usuario ({@code sub}) en {@link #WINDOW}; después, 429 hasta que pase la
 * ventana. Antes (S3-SEC-04) vivía en memoria: se perdía al reiniciar auth-api y no valía entre instancias.
 * <ul>
 *   <li>Un documento por fallo en {@code password_change_attempts} ({@code sub}, {@code at}); el conteo filtra por
 *       {@code at > ahora − WINDOW}, así que es exacto aunque el monitor TTL de Mongo (cada ~60 s) aún no borre.</li>
 *   <li>Índice TTL sobre {@code at} (expira a los 15 min) para que la colección no crezca; índice {@code sub, at}.</li>
 *   <li>Colección propia de auth-api; privilegios en {@code deploy/mongo/initdb/03-service-users.js}.</li>
 *   <li>Solo guarda el {@code sub} y la hora: ni la contraseña ni el email.</li>
 * </ul>
 * Si Mongo no responde, la excepción sube (500 vía el handler global): nunca se deja pasar sin contar.
 */
@Component
public class PasswordAttemptStore {

    static final String COLLECTION = "password_change_attempts";
    static final int MAX_FAILS = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final MongoTemplate mongo;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public PasswordAttemptStore(MongoTemplate mongo) {
        this(mongo, Clock.systemUTC());
    }

    PasswordAttemptStore(MongoTemplate mongo, Clock clock) {
        this.mongo = mongo;
        this.clock = clock;
        var idx = mongo.indexOps(COLLECTION);
        idx.ensureIndex(new Index().on("at", Sort.Direction.ASC).expire(WINDOW).named("ttl_at"));
        idx.ensureIndex(new Index().on("sub", Sort.Direction.ASC).on("at", Sort.Direction.ASC).named("sub_at"));
    }

    /** ¿{@code MAX_FAILS} o más fallos de este usuario dentro de la ventana? */
    public boolean isLimited(String sub) {
        Date since = Date.from(clock.instant().minus(WINDOW));
        long n = mongo.count(Query.query(Criteria.where("sub").is(sub).and("at").gt(since)), COLLECTION);
        return n >= MAX_FAILS;
    }

    public void fail(String sub) {
        mongo.insert(new Document("sub", sub).append("at", Date.from(clock.instant())), COLLECTION);
    }

    /** Cambio exitoso: se olvidan los fallos de este usuario. */
    public void reset(String sub) {
        mongo.remove(Query.query(Criteria.where("sub").is(sub)), COLLECTION);
    }
}
