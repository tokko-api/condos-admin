package com.condos.auth.tokens;

import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.HexFormat;

/**
 * S12-02/03: límite de peticiones por ventana fija, persistente y atómico (colección {@code auth_rate_limits}).
 * Cada ventana es un documento {@code _id = <clave>#<n.º de ventana>} al que se le hace {@code $inc} con upsert:
 * N instancias o peticiones en paralelo nunca pasan del máximo. Las claves con datos personales (correo) se guardan
 * como SHA-256 (nunca el correo). TTL de 2 h sobre {@code at}.
 * Si Mongo falla, la excepción sube (500): nunca se deja pasar sin contar.
 */
@Component
public class RateLimiter {

    static final String COLLECTION = "auth_rate_limits";

    private final MongoTemplate mongo;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public RateLimiter(MongoTemplate mongo) {
        this(mongo, Clock.systemUTC());
    }

    RateLimiter(MongoTemplate mongo, Clock clock) {
        this.mongo = mongo;
        this.clock = clock;
        mongo.indexOps(COLLECTION).ensureIndex(new Index().on("at", Sort.Direction.ASC).expire(Duration.ofHours(2)).named("ttl_at"));
    }

    /** ¿Cabe una petición más para {@code key} en la ventana actual? (la cuenta aunque no quepa) */
    public boolean tryAcquire(String key, int max, Duration window) {
        long slot = clock.millis() / window.toMillis();
        Document d = mongo.findAndModify(
                Query.query(Criteria.where("_id").is(key + "#" + slot)),
                new Update().inc("n", 1).setOnInsert("at", Date.from(clock.instant())),
                FindAndModifyOptions.options().upsert(true).returnNew(true),
                Document.class, COLLECTION);
        Number n = d == null ? null : (Number) d.get("n");
        return n != null && n.intValue() <= max;
    }

    /** Clave estable para un dato personal (correo): nunca se guarda en claro. */
    public static String hashed(String prefix, String value) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return prefix + ":" + HexFormat.of().formatHex(h, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
