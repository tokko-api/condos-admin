package com.condos.auth.it;

import com.condos.auth.accounts.AuthAccount;
import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.api.UserApiClient;
import com.condos.auth.service.AccountAuditStore;
import com.condos.auth.service.AccountManagementService;
import com.condos.auth.service.PasswordAttemptStore;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S6-04 (ARQ-32) con Mongo REAL: el límite de {@code PATCH /auth/me/password} sobrevive a un reinicio de auth-api
 * (una instancia NUEVA del store sobre la misma base sigue dando "limitado"), vale entre instancias, respeta la
 * ventana de 15 min y deja el índice TTL de 900 s sobre {@code at}. S6-05 (S6-REV-01): con peticiones en
 * paralelo, como máximo 5 llegan a verificar la contraseña (reserva atómica antes de bcrypt).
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
        for (int i = 0; i < 4; i++) assertThat(first.reserve("u1")).isPresent();
        assertThat(first.isLimited("u1")).isFalse();
        assertThat(first.reserve("u1")).isPresent();
        assertThat(first.isLimited("u1")).isTrue();
        assertThat(first.reserve("u1")).isEmpty();

        // "reinicio" de auth-api (o una segunda instancia): sigue limitado dentro de la ventana
        PasswordAttemptStore restarted = boot();
        assertThat(restarted.isLimited("u1")).isTrue();
        assertThat(restarted.reserve("u1")).isEmpty();
        assertThat(restarted.isLimited("u2")).isFalse();      // por usuario

        now.set(now.get().plusSeconds(14 * 60));
        assertThat(restarted.isLimited("u1")).isTrue();       // aún dentro de los 15 min
        now.set(now.get().plusSeconds(2 * 60));
        assertThat(restarted.isLimited("u1")).isFalse();      // pasó la ventana (aunque el TTL aún no borre)
        // las ranuras viejas se reutilizan (findAndModify condicionado) aunque el TTL no las haya borrado
        for (int i = 0; i < 5; i++) assertThat(restarted.reserve("u1")).isPresent();
        assertThat(restarted.reserve("u1")).isEmpty();
    }

    @Test
    void resetForgetsOnlyThatUser() throws Exception {
        PasswordAttemptStore s = boot();
        for (int i = 0; i < 5; i++) { s.reserve("u1"); s.reserve("u2"); }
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
        boot().reserve("u9");
        Document d = mongo.getDb().getCollection("password_change_attempts").find(new Document("sub", "u9")).first();
        assertThat(d).isNotNull();
        assertThat(d.keySet()).containsExactlyInAnyOrder("_id", "sub", "at");
        assertThat(d.getString("_id")).isEqualTo("u9#0");
    }

    // ---- S6-05 (S6-REV-01): atomicidad con peticiones en paralelo, de punta a punta por el servicio ----

    static final String GOOD = "gato verde en la azotea";   // relleno de baja entropía (DoD gitleaks)
    static final String NEW_PWD = "perro azul en el tejado";

    /** Servicio real sobre el store real; bcrypt simulado lento (80 ms) para que los hilos se traslapen. */
    AccountManagementService service(PasswordAttemptStore store, AtomicInteger verifications) {
        AuthAccountRepository accounts = mock(AuthAccountRepository.class);
        var acc = new AuthAccount();
        acc.id = "u1";
        acc.email = "u@example.com";
        acc.accountVersion = 1L;
        acc.passwordHash = "h";
        when(accounts.findById("u1")).thenReturn(Optional.of(acc));
        PasswordEncoder enc = mock(PasswordEncoder.class);
        when(enc.matches(anyString(), anyString())).thenAnswer(inv -> {
            verifications.incrementAndGet();
            Thread.sleep(80);
            return GOOD.equals(inv.getArgument(0));
        });
        when(enc.encode(anyString())).thenReturn("h2");
        return new AccountManagementService(accounts, enc, mock(UserApiClient.class), mock(AccountAuditStore.class), store,
                mock(com.condos.auth.service.BoardScopeClient.class), mock(com.condos.auth.tokens.AccountTokenService.class));
    }

    static HttpStatusCode call(Runnable r) {
        try {
            r.run();
            return HttpStatus.OK;
        } catch (ResponseStatusException e) {
            return e.getStatusCode();
        }
    }

    /** 20 hilos (repartidos en 2 "instancias" de auth-api) con la contraseña actual incorrecta → exactamente 5 × 401
     *  (5 verificaciones de contraseña) y 15 × 429. */
    @Test
    void parallelWrongPasswordsReachVerificationAtMostFiveTimes() throws Exception {
        AtomicInteger verifications = new AtomicInteger();
        PasswordAttemptStore a = boot();
        PasswordAttemptStore b = boot();
        var svcA = service(a, verifications);
        var svcB = service(b, verifications);
        Claims me = Jwts.claims().subject("u1").build();
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpStatusCode>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            var svc = i % 2 == 0 ? svcA : svcB;
            results.add(pool.submit(() -> {
                go.await();
                return call(() -> svc.changeOwnPassword(me, "incorrecta " + Thread.currentThread().getId(), NEW_PWD, "r"));
            }));
        }
        go.countDown();
        Map<Integer, Integer> byStatus = new TreeMap<>();
        for (var f : results) byStatus.merge(f.get(30, TimeUnit.SECONDS).value(), 1, Integer::sum);
        pool.shutdown();
        assertThat(byStatus).containsExactlyInAnyOrderEntriesOf(Map.of(401, 5, 429, 15));
        assertThat(verifications.get()).isEqualTo(5);
        assertThat(mongo.getDb().getCollection("password_change_attempts").countDocuments(new Document("sub", "u1"))).isEqualTo(5);
        // y la contraseña correcta tampoco pasa mientras dure la ventana
        assertThat(call(() -> svcA.changeOwnPassword(me, GOOD, NEW_PWD, "r")).value()).isEqualTo(429);
    }

    /** La contraseña actual correcta no consume intento (ni con la nueva inválida → 400); el éxito borra los fallos. */
    @Test
    void correctCurrentPasswordDoesNotConsumeAttempt() throws Exception {
        AtomicInteger verifications = new AtomicInteger();
        var svc = service(boot(), verifications);
        Claims me = Jwts.claims().subject("u1").build();
        for (int i = 0; i < 4; i++) assertThat(call(() -> svc.changeOwnPassword(me, "mala", NEW_PWD, "r")).value()).isEqualTo(401);
        for (int i = 0; i < 3; i++) assertThat(call(() -> svc.changeOwnPassword(me, GOOD, "corta", "r")).value()).isEqualTo(400);
        assertThat(mongo.getDb().getCollection("password_change_attempts").countDocuments(new Document("sub", "u1"))).isEqualTo(4);
        assertThat(call(() -> svc.changeOwnPassword(me, "mala", NEW_PWD, "r")).value()).isEqualTo(401); // 5.º fallo
        assertThat(call(() -> svc.changeOwnPassword(me, GOOD, NEW_PWD, "r")).value()).isEqualTo(429);

        mongo.getDb().getCollection("password_change_attempts").deleteMany(new Document());
        assertThat(call(() -> svc.changeOwnPassword(me, "mala", NEW_PWD, "r")).value()).isEqualTo(401);
        assertThat(call(() -> svc.changeOwnPassword(me, GOOD, NEW_PWD, "r")).value()).isEqualTo(200);
        assertThat(mongo.getDb().getCollection("password_change_attempts").countDocuments(new Document("sub", "u1"))).isZero();
    }

    /** release solo borra SU reserva: si la ranura ya es de otro intento (otro at), no la toca. */
    @Test
    void releaseOnlyRemovesItsOwnReservation() throws Exception {
        PasswordAttemptStore s = boot();
        var r = s.reserve("u1").orElseThrow();
        s.release(new PasswordAttemptStore.Reservation(r.id(), new java.util.Date(r.at().getTime() - 1)));
        assertThat(mongo.getDb().getCollection("password_change_attempts").countDocuments()).isEqualTo(1);
        s.release(r);
        assertThat(mongo.getDb().getCollection("password_change_attempts").countDocuments()).isZero();
    }
}
