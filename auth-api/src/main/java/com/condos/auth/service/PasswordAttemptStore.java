package com.condos.auth.service;

import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.Optional;

/**
 * S6-04 (ARQ-32) / S6-05 (S6-REV-01): límite de fallos de la contraseña actual en {@code PATCH /auth/me/password},
 * <b>persistente y atómico</b>: máximo {@link #MAX_FAILS} fallos por usuario ({@code sub}) en {@link #WINDOW};
 * después, 429 hasta que pase la ventana.
 * <ul>
 *   <li><b>Reservar antes de verificar.</b> Cada intento ocupa una de {@link #MAX_FAILS} "ranuras" por usuario:
 *       un documento con {@code _id = sub#i} (i = 0..4). Ocuparla es un {@code insert} (el índice único de
 *       {@code _id} garantiza que solo una petición la gane) o, si la ranura tiene un fallo de hace más de
 *       {@code WINDOW}, un {@code findAndModify} condicionado a ese {@code at} viejo. Sin ranura libre → 429, sin
 *       llegar a bcrypt. Así, aunque lleguen N peticiones en paralelo, como máximo {@link #MAX_FAILS} verifican la
 *       contraseña por ventana (antes: contar → bcrypt → insertar, sin atomicidad; 30 en paralelo pasaban).</li>
 *   <li>Contraseña actual incorrecta: la ranura queda ocupada (es el fallo). Correcta: {@link #release} la libera
 *       (no cuenta), y al guardar la contraseña nueva {@link #reset} borra los fallos del usuario.</li>
 *   <li>Índice TTL sobre {@code at} (900 s) para que la colección no crezca; índice {@code sub, at}.</li>
 *   <li>Colección propia de auth-api (find/insert/update/remove en {@code deploy/mongo/initdb/03-service-users.js}).</li>
 *   <li>Solo guarda el {@code sub} y la hora: ni la contraseña ni el email.</li>
 * </ul>
 * Si Mongo no responde, la excepción sube (500 vía el handler global): nunca se deja pasar sin contar.
 */
@Component
public class PasswordAttemptStore {

    static final String COLLECTION = "password_change_attempts";
    static final int MAX_FAILS = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    /** Ranura ocupada por un intento en curso; se identifica por {@code _id} y por su {@code at}. */
    public record Reservation(String id, Date at) {}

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

    /**
     * Reserva atómicamente un intento para {@code sub}. Vacío si ya hay {@link #MAX_FAILS} intentos dentro de la
     * ventana (→ 429).
     */
    public Optional<Reservation> reserve(String sub) {
        Date now = Date.from(clock.instant());
        Date since = Date.from(clock.instant().minus(WINDOW));
        for (int i = 0; i < MAX_FAILS; i++) {
            String id = sub + "#" + i;
            try {
                mongo.insert(new Document("_id", id).append("sub", sub).append("at", now), COLLECTION);
                return Optional.of(new Reservation(id, now));
            } catch (DuplicateKeyException taken) {
                // Ranura ocupada: solo se reutiliza si su fallo ya salió de la ventana (el TTL aún no lo borró).
                Document reclaimed = mongo.findAndModify(
                        Query.query(Criteria.where("_id").is(id).and("at").lte(since)),
                        Update.update("at", now),
                        FindAndModifyOptions.options().returnNew(true),
                        Document.class, COLLECTION);
                if (reclaimed != null) return Optional.of(new Reservation(id, now));
            }
        }
        return Optional.empty();
    }

    /** La contraseña actual fue correcta: el intento no cuenta (solo borra ESA reserva, si sigue siendo suya). */
    public void release(Reservation r) {
        mongo.remove(Query.query(Criteria.where("_id").is(r.id()).and("at").is(r.at())), COLLECTION);
    }

    /** ¿{@code MAX_FAILS} o más fallos de este usuario dentro de la ventana? (solo lectura) */
    public boolean isLimited(String sub) {
        Date since = Date.from(clock.instant().minus(WINDOW));
        long n = mongo.count(Query.query(Criteria.where("sub").is(sub).and("at").gt(since)), COLLECTION);
        return n >= MAX_FAILS;
    }

    /** Cambio exitoso: se olvidan los fallos de este usuario. */
    public void reset(String sub) {
        mongo.remove(Query.query(Criteria.where("sub").is(sub)), COLLECTION);
    }
}
