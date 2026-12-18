package com.condos.auth.it;

import com.condos.auth.service.PasswordAttemptStore;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S6-04 (ARQ-32) con Mongo REAL: el límite de {@code PATCH /auth/me/password} sobrevive a un reinicio de auth-api
 * (una instancia NUEVA del store sobre la misma base sigue dando "limitado"), vale entre instancias, respeta la
 * ventana de 15 min y deja el índice TTL de 900 s sobre {@code at}.
 */
@Tag("it")
@Testcontainers(disabledWithoutDocker = true)
class PasswordAttemptStoreIT {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");
    static com.mongodb.client.MongoClient client;
    static MongoTemplate mongo;

    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-18T12:00:00Z"));
    final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId z) { return this; }
        public Instant instant() { return now.get(); }
    };

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        try {
            MONGO.start();
        } catch (RuntimeException ex) {
            assumeTrue(false, "No se pudo iniciar mongo:7: " + ex.getMessage());
        }
        client = MongoClients.create(MONGO.getReplicaSetUrl("condos"));
        mongo = new MongoTemplate(client, "condos");
    }

    @AfterAll
    static void stop() {
        if (client != null) client.close();
    }

    @BeforeEach
    void clean() {
        mongo.getDb().getCollection("password_change_attempts").deleteMany(new Document());
    }

    /** Simula un arranque de auth-api: instancia nueva (constructor de paquete con reloj controlado). */
    PasswordAttemptStore boot() throws Exception {
        Constructor<PasswordAttemptStore> c = PasswordAttemptStore.class.getDeclaredConstructor(MongoTemplate.class, Clock.class);
        c.setAccessible(true);
        return c.newInstance(mongo, clock);
    }

    @Test
    void fiveFailsSurviveRestartAndOtherInstances() throws Exception {
        PasswordAttemptStore first = boot();
        for (int i = 0; i < 4; i++) first.fail("u1");
        assertThat(first.isLimited("u1")).isFalse();
        first.fail("u1");
        assertThat(first.isLimited("u1")).isTrue();

        // "reinicio" de auth-api (o una segunda instancia): sigue limitado dentro de la ventana
        PasswordAttemptStore restarted = boot();
        assertThat(restarted.isLimited("u1")).isTrue();
        assertThat(restarted.isLimited("u2")).isFalse();      // por usuario

        now.set(now.get().plusSeconds(14 * 60));
        assertThat(restarted.isLimited("u1")).isTrue();       // aún dentro de los 15 min
        now.set(now.get().plusSeconds(2 * 60));
        assertThat(restarted.isLimited("u1")).isFalse();      // pasó la ventana (aunque el TTL aún no borre)
    }

    @Test
    void resetForgetsOnlyThatUser() throws Exception {
        PasswordAttemptStore s = boot();
        for (int i = 0; i < 5; i++) { s.fail("u1"); s.fail("u2"); }
        s.reset("u1");
        assertThat(boot().isLimited("u1")).isFalse();
        assertThat(boot().isLimited("u2")).isTrue();
    }

    @Test
    void ttlIndexOnAtExpiresAfter15Minutes() throws Exception {
        boot();
        boot(); // idempotente: el segundo arranque no falla con el índice ya creado
        Document ttl = null;
        for (Document d : mongo.getDb().getCollection("password_change_attempts").listIndexes()) {
            if ("ttl_at".equals(d.getString("name"))) ttl = d;
        }
        assertThat(ttl).isNotNull();
        assertThat(ttl.get("key", Document.class)).containsEntry("at", 1);
        assertThat(((Number) ttl.get("expireAfterSeconds")).longValue()).isEqualTo(900L);
    }

    @Test
    void storesOnlySubAndTime() throws Exception {
        boot().fail("u9");
        Document d = mongo.getDb().getCollection("password_change_attempts").find(new Document("sub", "u9")).first();
        assertThat(d).isNotNull();
        assertThat(d.keySet()).containsExactlyInAnyOrder("_id", "sub", "at");
    }
}
