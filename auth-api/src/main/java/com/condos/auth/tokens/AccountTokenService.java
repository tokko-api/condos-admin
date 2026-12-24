package com.condos.auth.tokens;

import org.bson.Document;
import org.bson.types.ObjectId;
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
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * S12-02/03: tokens de un solo uso para restablecer la contraseña (RESET, 60 min) y definirla por invitación
 * (INVITE, 72 h), en la colección {@code auth_tokens}.
 * <ul>
 *   <li>32 bytes de {@link SecureRandom} en base64url (43 caracteres). Solo se guarda su SHA-256 como {@code _id};
 *       el token en claro existe únicamente en el correo.</li>
 *   <li>Emitir uno nuevo invalida los anteriores vigentes de la misma cuenta y propósito.</li>
 *   <li>Consumir es un {@code findAndModify} condicionado a "sin usar y sin vencer": dos peticiones simultáneas con el
 *       mismo token nunca ganan las dos.</li>
 *   <li>Índice TTL: los documentos se borran 7 días después de vencer; índice {@code accountId, purpose}.</li>
 * </ul>
 * Nunca se loguea el token ni su hash.
 */
@Component
public class AccountTokenService {

    public enum Purpose { RESET, INVITE }

    public record TokenDoc(String accountId, Purpose purpose, Date expiresAt) {}

    static final String COLLECTION = "auth_tokens";
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final MongoTemplate mongo;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AccountTokenService(MongoTemplate mongo) {
        this(mongo, Clock.systemUTC());
    }

    AccountTokenService(MongoTemplate mongo, Clock clock) {
        this.mongo = mongo;
        this.clock = clock;
        var idx = mongo.indexOps(COLLECTION);
        idx.ensureIndex(new Index().on("expiresAt", Sort.Direction.ASC).expire(7, TimeUnit.DAYS).named("ttl_expiresAt"));
        idx.ensureIndex(new Index().on("accountId", Sort.Direction.ASC).on("purpose", Sort.Direction.ASC).named("account_purpose"));
    }

    /**
     * Emite un token nuevo (invalida los vigentes de esa cuenta y propósito) y devuelve el valor en claro.
     * <p>S12-06 (S12-REV-04): sin ventana entre invalidar e insertar. Primero se inserta; luego se invalidan los
     * vigentes "anteriores" (orden total por {@code createdAt} y, en empate, por {@code _id}), y si ya existe uno
     * vigente "posterior" se invalida el propio. Con emisiones simultáneas queda vigente exactamente uno (el mayor):
     * nadie lo invalida, y cualquier otro lo invalida el mayor (si ya estaba insertado) o él mismo al ver al mayor.
     */
    public String issue(String accountId, Purpose purpose, Duration ttl) {
        Date now = Date.from(clock.instant());
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String id = hash(token);
        // Orden de emisión sin empates: ObjectId (marca de tiempo + contador monotónico del proceso). Antes se desempataba
        // por el hash del token (aleatorio) y, con dos emisiones en el mismo milisegundo, a veces se invalidaba el nuevo.
        ObjectId seq = new ObjectId();
        mongo.insert(new Document("_id", id)
                .append("accountId", accountId)
                .append("purpose", purpose.name())
                .append("seq", seq)
                .append("createdAt", now)
                .append("expiresAt", Date.from(clock.instant().plus(ttl)))
                .append("usedAt", null), COLLECTION);
        // Los pendientes anteriores (seq menor) quedan invalidados; los antiguos sin seq también.
        Criteria older = new Criteria().orOperator(Criteria.where("seq").lt(seq), Criteria.where("seq").exists(false));
        mongo.updateMulti(Query.query(pending(accountId, purpose).andOperator(older)), Update.update("usedAt", now), COLLECTION);
        // Si otra emisión concurrente es posterior, esta queda invalidada (gana la última).
        if (mongo.exists(Query.query(pending(accountId, purpose).and("seq").gt(seq)), COLLECTION)) {
            mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("usedAt").is(null)), Update.update("usedAt", now), COLLECTION);
        }
        return token;
    }

    private static Criteria pending(String accountId, Purpose purpose) {
        return Criteria.where("accountId").is(accountId).and("purpose").is(purpose.name()).and("usedAt").is(null);
    }

    /** Token vigente (sin consumirlo), o vacío si no existe, es de otro propósito, ya se usó o venció. */
    public Optional<TokenDoc> peek(String token, Purpose purpose) {
        if (!wellFormed(token)) return Optional.empty();
        Document d = mongo.findOne(valid(token, purpose), Document.class, COLLECTION);
        return Optional.ofNullable(d).map(AccountTokenService::toDoc);
    }

    /** Consume el token de forma atómica (un solo uso). */
    public Optional<TokenDoc> consume(String token, Purpose purpose) {
        if (!wellFormed(token)) return Optional.empty();
        Document d = mongo.findAndModify(valid(token, purpose), Update.update("usedAt", Date.from(clock.instant())),
                FindAndModifyOptions.options().returnNew(true), Document.class, COLLECTION);
        return Optional.ofNullable(d).map(AccountTokenService::toDoc);
    }

    /** Invalida TODOS los tokens vigentes de la cuenta (tras cambiar la contraseña). */
    public void invalidateAll(String accountId) {
        mongo.updateMulti(Query.query(Criteria.where("accountId").is(accountId).and("usedAt").is(null)),
                Update.update("usedAt", Date.from(clock.instant())), COLLECTION);
    }

    private Query valid(String token, Purpose purpose) {
        return Query.query(Criteria.where("_id").is(hash(token)).and("purpose").is(purpose.name())
                .and("usedAt").is(null).and("expiresAt").gt(Date.from(clock.instant())));
    }

    static boolean wellFormed(String token) {
        return token != null && FORMAT.matcher(token).matches();
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static TokenDoc toDoc(Document d) {
        return new TokenDoc(d.getString("accountId"), Purpose.valueOf(d.getString("purpose")), d.getDate("expiresAt"));
    }
}
