package com.condos.shared.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S4-02: reglas del verificador de {@code ver} (igual/mayor/menor, caché, auth-api caído, cuenta inexistente). */
class RemoteAccountVersionCheckerTest {

    /** Reloj manipulable. */
    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-18T10:00:00Z"));
        void advance(Duration d) { now.updateAndGet(i -> i.plus(d)); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    final MutableClock clock = new MutableClock();
    final AtomicLong current = new AtomicLong(3);
    final AtomicInteger calls = new AtomicInteger();
    volatile boolean authDown = false;
    volatile boolean exists = true;

    final RemoteAccountVersionChecker checker = new RemoteAccountVersionChecker(sub -> {
        calls.incrementAndGet();
        if (authDown) throw new java.io.IOException("connection refused");
        return exists ? current.get() : null;
    }, Duration.ofSeconds(30), clock);

    @Test
    void equalOrGreaterVersionPasses_olderIsRejected() {
        assertThat(checker.isCurrent("u1", 3)).isTrue();
        assertThat(checker.isCurrent("u1", 4)).isTrue();
        assertThat(checker.isCurrent("u1", 2)).isFalse();
    }

    @Test
    void cachedPerSubjectForTtl_thenRefreshed() {
        assertThat(checker.isCurrent("u1", 3)).isTrue();
        current.set(4);                                  // p. ej. suspendido en auth-api
        assertThat(checker.isCurrent("u1", 3)).isTrue(); // dentro del TTL: decide la caché
        assertThat(calls).hasValue(1);
        clock.advance(Duration.ofSeconds(30));           // vence la entrada
        assertThat(checker.isCurrent("u1", 3)).isFalse();
        assertThat(calls).hasValue(2);
        assertThat(checker.isCurrent("u2", 4)).isTrue(); // otro sub, otra entrada
        assertThat(calls).hasValue(3);
    }

    @Test
    void authDownWithoutValidCacheIsFailClosed() {
        authDown = true;
        assertThat(checker.isCurrent("u1", 3)).isFalse();
    }

    @Test
    void authDownWithValidCacheEntryStillUsesIt() {
        assertThat(checker.isCurrent("u1", 3)).isTrue();
        authDown = true;
        clock.advance(Duration.ofSeconds(29));
        assertThat(checker.isCurrent("u1", 3)).isTrue();  // entrada vigente
        clock.advance(Duration.ofSeconds(1));
        assertThat(checker.isCurrent("u1", 3)).isFalse(); // vencida y auth-api caído → 401
    }

    @Test
    void unknownAccountOrBlankSubjectIsRejected() {
        exists = false;
        assertThat(checker.isCurrent("ghost", Long.MAX_VALUE - 1)).isFalse();
        assertThat(checker.isCurrent(null, 1)).isFalse();
        assertThat(checker.isCurrent(" ", 1)).isFalse();
    }

    @Test
    void cacheIsBounded() {
        for (int i = 0; i < RemoteAccountVersionChecker.MAX_ENTRIES + 5; i++) checker.isCurrent("u" + i, 3);
        assertThat(checker.cacheSize()).isLessThanOrEqualTo(RemoteAccountVersionChecker.MAX_ENTRIES);
    }

    @Test
    void parsesAuthApiBody() {
        assertThat(RemoteAccountVersionChecker.parseVersion("{\"version\": 7}")).isEqualTo(7L);
        assertThatThrownBy(() -> RemoteAccountVersionChecker.parseVersion("{}")).isInstanceOf(IllegalStateException.class);
    }

    // ===== S4-05 (S4-SEC-01): caché negativa, single-flight y timeouts =====

    @Test
    void concurrentRequestsForSameSubjectShareOneCall() throws Exception {
        int n = 16;
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger slowCalls = new AtomicInteger();
        var sf = new RemoteAccountVersionChecker(sub -> {
            slowCalls.incrementAndGet();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS); // auth-api lento: los demás hilos llegan mientras tanto
            return 3L;
        }, Duration.ofSeconds(30), clock);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        try {
            var start = new java.util.concurrent.CyclicBarrier(n);
            var results = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < n; i++) results.add(pool.submit(() -> { start.await(); return sf.isCurrent("same", 3); }));
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (slowCalls.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            Thread.sleep(200); // los demás hilos quedan esperando la llamada en curso
            release.countDown();
            for (var f : results) assertThat(f.get(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(slowCalls).hasValue(1);
    }

    @Test
    void authDownIsRememberedBrieflySoNextRequestDoesNotWaitTheTimeout() {
        AtomicInteger slowCalls = new AtomicInteger();
        var nc = new RemoteAccountVersionChecker(sub -> {
            slowCalls.incrementAndGet();
            Thread.sleep(300); // simula el timeout de conexión
            throw new java.net.http.HttpConnectTimeoutException("timeout");
        }, Duration.ofSeconds(30), Duration.ofSeconds(5), clock);

        long t0 = System.nanoTime();
        assertThat(nc.isCurrent("u1", 3)).isFalse();                // fail-closed
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThanOrEqualTo(Duration.ofMillis(300));

        clock.advance(Duration.ofSeconds(4));
        long t1 = System.nanoTime();
        assertThat(nc.isCurrent("u1", 3)).isFalse();                // dentro de la ventana: sin esperar
        assertThat(Duration.ofNanos(System.nanoTime() - t1)).isLessThan(Duration.ofMillis(150));
        assertThat(slowCalls).hasValue(1);

        clock.advance(Duration.ofSeconds(1));                       // vence la caché negativa → se reintenta
        assertThat(nc.isCurrent("u1", 3)).isFalse();
        assertThat(slowCalls).hasValue(2);
    }

    @Test
    void negativeCacheExpiresAndRecoveryIsPickedUp() {
        authDown = true;
        assertThat(checker.isCurrent("u1", 3)).isFalse();
        authDown = false;
        assertThat(checker.isCurrent("u1", 3)).isFalse();  // aún en la ventana de 5 s
        assertThat(calls).hasValue(1);
        clock.advance(RemoteAccountVersionChecker.DEFAULT_FAILURE_TTL);
        assertThat(checker.isCurrent("u1", 3)).isTrue();   // auth-api volvió
        assertThat(calls).hasValue(2);
    }

    @Test
    void httpTimeoutsAreShortAndCapped() {
        assertThat(RemoteAccountVersionChecker.clamp(Duration.ofMillis(500), RemoteAccountVersionChecker.MAX_CONNECT_TIMEOUT))
                .isEqualTo(Duration.ofMillis(500));
        assertThat(RemoteAccountVersionChecker.clamp(Duration.ofSeconds(10), RemoteAccountVersionChecker.MAX_CONNECT_TIMEOUT))
                .isEqualTo(Duration.ofSeconds(1));
        assertThat(RemoteAccountVersionChecker.clamp(Duration.ZERO, RemoteAccountVersionChecker.MAX_READ_TIMEOUT))
                .isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void unreachableAuthApiFailsFastAndClosed() {
        // Puerto cerrado en loopback: la conexión se rechaza dentro del tope de 1 s + 2 s.
        var real = RemoteAccountVersionChecker.http("http://127.0.0.1:1", "x".repeat(32), Duration.ofSeconds(30));
        long t0 = System.nanoTime();
        assertThat(real.isCurrent("u1", 1)).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(3));
        long t1 = System.nanoTime();
        assertThat(real.isCurrent("u1", 1)).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - t1)).isLessThan(Duration.ofMillis(100));
    }
}
