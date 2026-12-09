package com.ramesh.api_gateway.ratelimit;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One token bucket per key (client IP, user), so one noisy client can only exhaust
 * its own bucket. Buckets idle longer than {@code idleTtl} are evicted, and the
 * number of tracked keys is capped: when the cap is reached and nothing is idle, a
 * new key is refused rather than growing memory without bound (a key-spraying flood
 * is itself rate-limited, existing clients keep their buckets).
 *
 * <p>Buckets are per gateway instance: N replicas allow up to N times the configured
 * rate per key. A cluster-wide limit would need a shared store (e.g. Redis).
 */
public final class KeyedRateLimiter {

    public enum Decision { ALLOWED, REJECTED, REJECTED_KEY_CAPACITY }

    private record Bucket(RateLimiter limiter, AtomicLong lastSeenMillis) { }

    private final String layer;
    private final RateLimiterConfig config;
    private final int maxKeys;
    private final long idleTtlMillis;
    private final Clock clock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong lastSweepMillis;

    public KeyedRateLimiter(String layer, int limitForPeriod, Duration refreshPeriod,
                            int maxKeys, Duration idleTtl, Clock clock) {
        if (idleTtl.compareTo(refreshPeriod) < 0) {
            throw new IllegalArgumentException("idleTtl must be >= refreshPeriod, or evicting a bucket would reset it early");
        }
        this.layer = layer;
        this.config = RateLimiterConfig.custom()
                .limitForPeriod(limitForPeriod)
                .limitRefreshPeriod(refreshPeriod)
                .timeoutDuration(Duration.ZERO)
                .build();
        this.maxKeys = maxKeys;
        this.idleTtlMillis = idleTtl.toMillis();
        this.clock = clock;
        this.lastSweepMillis = new AtomicLong(clock.millis());
    }

    public Decision tryAcquire(String key) {
        long now = clock.millis();
        sweepIfDue(now);

        Bucket bucket = buckets.get(key);
        if (bucket == null) {
            if (buckets.size() >= maxKeys) {
                sweep(now);
                if (buckets.size() >= maxKeys) {
                    return Decision.REJECTED_KEY_CAPACITY;
                }
            }
            bucket = buckets.computeIfAbsent(key,
                    k -> new Bucket(RateLimiter.of(layer, config), new AtomicLong(now)));
        }
        bucket.lastSeenMillis().set(now);
        return bucket.limiter().acquirePermission() ? Decision.ALLOWED : Decision.REJECTED;
    }

    public String layer() {
        return layer;
    }

    public int trackedKeys() {
        return buckets.size();
    }

    private void sweepIfDue(long now) {
        long last = lastSweepMillis.get();
        if (now - last >= idleTtlMillis && lastSweepMillis.compareAndSet(last, now)) {
            sweep(now);
        }
    }

    private void sweep(long now) {
        buckets.entrySet().removeIf(e -> now - e.getValue().lastSeenMillis().get() >= idleTtlMillis);
    }
}
