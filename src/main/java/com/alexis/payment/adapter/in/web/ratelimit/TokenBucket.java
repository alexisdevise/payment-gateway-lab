package com.alexis.payment.adapter.in.web.ratelimit;

import java.util.function.LongSupplier;

/**
 * Token bucket of one consumer: {@code capacity} tokens at most (the burst), {@code refillPerSecond} tokens added per
 * second, one token per request. Lazy refill (computed from the elapsed time at each call: no background thread),
 * thread-safe (one short lock per bucket, no blocking call inside it).
 *
 * <p>Integer arithmetic only, no rounding drift: the balance is counted in 1/10^9 of a token, so that
 * {@code refillPerSecond} tokens per second is exactly {@code refillPerSecond} units per nanosecond. The time comes
 * from a monotonic nanosecond source ({@code System::nanoTime} in production, a mutable value in tests). A source going
 * backwards refills nothing and resynchronizes.
 */
public final class TokenBucket {

    /** Largest capacity / rate: keeps every product below {@code Long.MAX_VALUE}. */
    public static final int MAX_SETTING = 1_000_000;

    private static final long UNITS_PER_TOKEN = 1_000_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    /** A refusal is logged at most once per this interval and per bucket (the first one at once). */
    static final long LOG_INTERVAL_NANOS = 10 * NANOS_PER_SECOND;

    /**
     * Outcome of one request. {@code retryAfterSeconds}: 0 when allowed, else whole seconds, at least 1 (always 1
     * with the 1 token per second minimum refill; the ceiling is a guard if slower rates are ever allowed).
     * {@code log}: this refusal should be logged; {@code suppressed}: refusals not logged since the last logged one.
     */
    public record Decision(boolean allowed, long retryAfterSeconds, boolean log, long suppressed) {
    }

    private static final Decision ALLOWED = new Decision(true, 0, false, 0);

    private final long capacityUnits;
    private final long refillUnitsPerNano;
    private final LongSupplier nanoTime;

    private long units;
    private long lastRefillNanos;
    private boolean logged;
    private long lastLoggedNanos;
    private long suppressed;

    public TokenBucket(int capacity, int refillPerSecond, LongSupplier nanoTime) {
        if (capacity < 1 || capacity > MAX_SETTING) {
            throw new IllegalArgumentException("capacity must be in 1.." + MAX_SETTING);
        }
        if (refillPerSecond < 1 || refillPerSecond > MAX_SETTING) {
            throw new IllegalArgumentException("refillPerSecond must be in 1.." + MAX_SETTING);
        }
        this.capacityUnits = capacity * UNITS_PER_TOKEN;
        this.refillUnitsPerNano = refillPerSecond;
        this.nanoTime = nanoTime;
        this.units = capacityUnits;   // starts full: a new consumer may burst at once
        this.lastRefillNanos = nanoTime.getAsLong();
    }

    /** Takes one token if there is one; otherwise says how long until there is one. */
    public synchronized Decision tryAcquire() {
        refill();
        if (units >= UNITS_PER_TOKEN) {
            units -= UNITS_PER_TOKEN;
            return ALLOWED;
        }
        long waitNanos = Math.ceilDiv(UNITS_PER_TOKEN - units, refillUnitsPerNano);
        long retryAfter = Math.max(1, Math.ceilDiv(waitNanos, NANOS_PER_SECOND));
        // Log throttle (a flood of refusals must not flood the logs): same lock, same time source as the bucket.
        long now = lastRefillNanos;
        if (!logged || now - lastLoggedNanos >= LOG_INTERVAL_NANOS || now - lastLoggedNanos < 0) {
            long hidden = suppressed;
            suppressed = 0;
            logged = true;
            lastLoggedNanos = now;
            return new Decision(false, retryAfter, true, hidden);
        }
        suppressed++;
        return new Decision(false, retryAfter, false, 0);
    }

    private void refill() {
        long now = nanoTime.getAsLong();
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) {
            // Same instant: nothing to add. Backwards: resynchronize on the new reading, add nothing.
            lastRefillNanos = elapsed < 0 ? now : lastRefillNanos;
            return;
        }
        lastRefillNanos = now;
        long nanosToFull = Math.ceilDiv(capacityUnits - units, refillUnitsPerNano);
        // elapsed < nanosToFull: elapsed * rate < capacityUnits, no overflow; otherwise full (also covers a huge gap).
        units = elapsed >= nanosToFull ? capacityUnits : units + elapsed * refillUnitsPerNano;
    }
}
