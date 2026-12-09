package com.ramesh.api_gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ramesh.api_gateway.ratelimit.KeyedRateLimiter.Decision.ALLOWED;
import static com.ramesh.api_gateway.ratelimit.KeyedRateLimiter.Decision.REJECTED;
import static com.ramesh.api_gateway.ratelimit.KeyedRateLimiter.Decision.REJECTED_KEY_CAPACITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyedRateLimiterTest {

    /** Clock the test can move forward. */
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-09T00:00:00Z");
        void advance(Duration d) { now = now.plus(d); }
        @Override public Instant instant() { return now; }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
    }

    private final MutableClock clock = new MutableClock();

    @Test
    void exhaustingOneKeyDoesNotAffectAnother() {
        var limiter = new KeyedRateLimiter("t", 3, Duration.ofMinutes(1), 100, Duration.ofMinutes(5), clock);
        for (int i = 0; i < 3; i++) assertThat(limiter.tryAcquire("noisy")).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire("noisy")).isEqualTo(REJECTED);
        assertThat(limiter.tryAcquire("quiet")).isEqualTo(ALLOWED);
    }

    @Test
    void bucketRefillsAfterTheRefreshPeriod() throws InterruptedException {
        var limiter = new KeyedRateLimiter("t", 2, Duration.ofMillis(200), 100, Duration.ofSeconds(5), clock);
        limiter.tryAcquire("k");
        limiter.tryAcquire("k");
        assertThat(limiter.tryAcquire("k")).isEqualTo(REJECTED);
        Thread.sleep(450);
        assertThat(limiter.tryAcquire("k")).isEqualTo(ALLOWED);
    }

    @Test
    void newKeysAreRefusedAtCapacityButExistingKeysKeepWorking() {
        var limiter = new KeyedRateLimiter("t", 10, Duration.ofMinutes(1), 2, Duration.ofMinutes(5), clock);
        assertThat(limiter.tryAcquire("a")).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire("b")).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire("c")).isEqualTo(REJECTED_KEY_CAPACITY);
        assertThat(limiter.tryAcquire("a")).isEqualTo(ALLOWED);
        assertThat(limiter.trackedKeys()).isEqualTo(2);
    }

    @Test
    void idleKeysAreEvictedSoMemoryIsBounded() {
        var limiter = new KeyedRateLimiter("t", 10, Duration.ofSeconds(1), 2, Duration.ofSeconds(60), clock);
        limiter.tryAcquire("a");
        limiter.tryAcquire("b");
        clock.advance(Duration.ofSeconds(61));
        assertThat(limiter.tryAcquire("c")).isEqualTo(ALLOWED);
        assertThat(limiter.trackedKeys()).isEqualTo(1);
    }

    @Test
    void underConcurrencyAKeyNeverGetsMoreThanItsLimit() throws Exception {
        var limiter = new KeyedRateLimiter("t", 20, Duration.ofMinutes(1), 1000, Duration.ofMinutes(5), clock);
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 500; i++) {
                pool.submit(() -> {
                    start.await();
                    if (limiter.tryAcquire("hot") == ALLOWED) allowed.incrementAndGet();
                    return null;
                });
            }
            start.countDown();
        }
        assertThat(allowed.get()).isEqualTo(20);
        assertThat(limiter.trackedKeys()).isEqualTo(1);
    }

    @Test
    void rejectsAnIdleTtlShorterThanTheRefreshPeriod() {
        assertThatThrownBy(() -> new KeyedRateLimiter("t", 1, Duration.ofSeconds(10), 1, Duration.ofSeconds(1), clock))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
