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
}
