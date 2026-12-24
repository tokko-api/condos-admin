package com.condos.auth.it;

import com.condos.auth.tokens.AccountTokenService;
import com.condos.auth.tokens.AccountTokenService.Purpose;
import com.condos.auth.tokens.RateLimiter;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.Constructor;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S12-02/03 con Mongo REAL: tokens de un solo uso (también con peticiones en paralelo), guardados como hash, con
 * expiración, que invalidan a los anteriores; y límite de peticiones atómico entre instancias.
 */
@Tag("it")
@Testcontainers(disabledWithoutDocker = true)
class AccountTokensIT {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");
    static com.mongodb.client.MongoClient client;
    static MongoTemplate mongo;

    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-23T12:00:00Z"));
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
        mongo.getDb().getCollection("auth_tokens").deleteMany(new Document());
        mongo.getDb().getCollection("auth_rate_limits").deleteMany(new Document());
    }

    <T> T boot(Class<T> type) throws Exception {
        Constructor<T> c = type.getDeclaredConstructor(MongoTemplate.class, Clock.class);
        c.setAccessible(true);
        return c.newInstance(mongo, clock);
    }

    @Test
    void tokenIsRandomHashedSingleUseAndPurposeBound() throws Exception {
        var svc = boot(AccountTokenService.class);
        String t = svc.issue("acc1", Purpose.RESET, Duration.ofMinutes(60));
        assertThat(t).matches("[A-Za-z0-9_-]{43}");
        // en la base nunca está el token en claro
        Document d = mongo.getDb().getCollection("auth_tokens").find().first();
        assertThat(d.toJson()).doesNotContain(t);
        assertThat(d.getString("_id")).hasSize(64);
        assertThat(svc.peek(t, Purpose.INVITE)).isEmpty();          // otro propósito
        assertThat(svc.peek(t, Purpose.RESET)).isPresent();         // peek no consume
        assertThat(svc.consume(t, Purpose.RESET)).get().extracting(AccountTokenService.TokenDoc::accountId).isEqualTo("acc1");
        assertThat(svc.consume(t, Purpose.RESET)).isEmpty();        // un solo uso
        assertThat(svc.peek(t, Purpose.RESET)).isEmpty();
        assertThat(svc.peek("x".repeat(10), Purpose.RESET)).isEmpty();
        assertThat(svc.issue("acc1", Purpose.RESET, Duration.ofMinutes(60))).isNotEqualTo(t);
    }

    @org.junit.jupiter.api.RepeatedTest(20) // con reloj fijo las emisiones empatan en createdAt: el orden no debe depender del azar
    void newTokenAlwaysInvalidatesPreviousEvenInSameInstant() throws Exception {
        var svc = boot(AccountTokenService.class);
        String a = svc.issue("acc9", Purpose.RESET, Duration.ofMinutes(60));
        String b = svc.issue("acc9", Purpose.RESET, Duration.ofMinutes(60));
        String c = svc.issue("acc9", Purpose.RESET, Duration.ofMinutes(60));
        assertThat(svc.peek(a, Purpose.RESET)).isEmpty();
        assertThat(svc.peek(b, Purpose.RESET)).isEmpty();
        assertThat(svc.peek(c, Purpose.RESET)).isPresent();
    }

    @Test
    void expiresAndNewTokenInvalidatesPrevious() throws Exception {
        var svc = boot(AccountTokenService.class);
        String first = svc.issue("acc1", Purpose.INVITE, Duration.ofHours(72));
        String second = svc.issue("acc1", Purpose.INVITE, Duration.ofHours(72));
        assertThat(svc.peek(first, Purpose.INVITE)).isEmpty();
        assertThat(svc.peek(second, Purpose.INVITE)).isPresent();
        now.set(now.get().plus(Duration.ofHours(72)).plusSeconds(1));
        assertThat(svc.consume(second, Purpose.INVITE)).isEmpty();

        String reset = svc.issue("acc2", Purpose.RESET, Duration.ofMinutes(60));
        now.set(now.get().plusSeconds(59 * 60));
        assertThat(svc.peek(reset, Purpose.RESET)).isPresent();
        svc.invalidateAll("acc2");
        assertThat(svc.peek(reset, Purpose.RESET)).isEmpty();
        assertThat(mongo.getDb().getCollection("auth_tokens").listIndexes().into(new ArrayList<>()).toString())
                .contains("ttl_expiresAt").contains("expireAfterSeconds=604800");
    }

    @Test
    void parallelConsumeOnlyOneWins() throws Exception {
        var svc = boot(AccountTokenService.class);
        for (int round = 0; round < 10; round++) {
            String t = svc.issue("acc" + round, Purpose.RESET, Duration.ofMinutes(60));
            int n = 12;
            var pool = Executors.newFixedThreadPool(n);
            var go = new CountDownLatch(1);
            var wins = new AtomicInteger();
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) fs.add(pool.submit(() -> {
                go.await();
                if (svc.consume(t, Purpose.RESET).isPresent()) wins.incrementAndGet();
                return null;
            }));
            go.countDown();
            for (var f : fs) f.get(20, TimeUnit.SECONDS);
            pool.shutdown();
            assertThat(wins.get()).isEqualTo(1);
        }
    }

    @Test
    void rateLimiterIsAtomicAcrossInstancesAndWindows() throws Exception {
        var a = boot(RateLimiter.class);
        var b = boot(RateLimiter.class);
        int n = 20;
        var pool = Executors.newFixedThreadPool(n);
        var go = new CountDownLatch(1);
        var allowed = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            RateLimiter r = i % 2 == 0 ? a : b;
            fs.add(pool.submit(() -> {
                go.await();
                if (r.tryAcquire("forgot-ip:203.0.113.7", 3, Duration.ofMinutes(15))) allowed.incrementAndGet();
                return null;
            }));
        }
        go.countDown();
        for (var f : fs) f.get(20, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(allowed.get()).isEqualTo(3);
        assertThat(a.tryAcquire("forgot-ip:198.51.100.1", 3, Duration.ofMinutes(15))).isTrue(); // por clave
        now.set(now.get().plus(Duration.ofMinutes(15)));
        assertThat(b.tryAcquire("forgot-ip:203.0.113.7", 3, Duration.ofMinutes(15))).isTrue();   // ventana nueva
        String k = RateLimiter.hashed("forgot-email", "ana@example.invalid");
        assertThat(k).doesNotContain("ana").startsWith("forgot-email:");
    }

    /** S12-06 (S12-REV-04): emisiones simultáneas de la misma cuenta y propósito dejan UN solo enlace vigente. */
    @RepeatedTest(5)
    void concurrentIssueLeavesExactlyOneValidToken() throws Exception {
        var svc = boot(AccountTokenService.class);
        int n = 12;
        var pool = Executors.newFixedThreadPool(n);
        var start = new CountDownLatch(1);
        List<Future<String>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> { start.await(); return svc.issue("acc-par", Purpose.RESET, Duration.ofMinutes(60)); }));
        }
        start.countDown();
        List<String> tokens = new ArrayList<>();
        for (var f : fs) tokens.add(f.get(30, TimeUnit.SECONDS));
        pool.shutdown();
        long valid = tokens.stream().filter(t -> svc.peek(t, Purpose.RESET).isPresent()).count();
        assertThat(valid).isEqualTo(1);
        assertThat(mongo.getDb().getCollection("auth_tokens").countDocuments(new Document("usedAt", null))).isEqualTo(1);
    }
}
