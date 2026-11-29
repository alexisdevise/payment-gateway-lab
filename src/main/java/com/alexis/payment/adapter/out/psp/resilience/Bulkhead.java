package com.alexis.payment.adapter.out.psp.resilience;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Caps the calls in flight to ONE PSP, so a slow PSP cannot take every request thread (and the connection pool) of
 * the replica: past {@code maxConcurrentCalls}, a call waits at most {@code maxWait} for a slot, then is rejected
 * without being sent. Thread-safe (a fair {@link Semaphore}).
 */
public final class Bulkhead {

    private final int maxConcurrentCalls;
    private final Duration maxWait;
    private final Semaphore slots;

    public Bulkhead(int maxConcurrentCalls, Duration maxWait) {
        if (maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("maxConcurrentCalls must be >= 1");
        }
        if (maxWait == null || maxWait.isNegative()) {
            throw new IllegalArgumentException("maxWait must be >= 0");
        }
        this.maxConcurrentCalls = maxConcurrentCalls;
        this.maxWait = maxWait;
        this.slots = new Semaphore(maxConcurrentCalls, true);
    }

    /**
     * {@code true}: a slot is held, {@link #release()} it in a {@code finally}. {@code false}: full after
     * {@code maxWait} (or the thread was interrupted while waiting: the flag is restored), nothing to release.
     */
    public boolean tryAcquire() {
        try {
            return slots.tryAcquire(maxWait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void release() {
        slots.release();
    }

    /** Calls in flight now. */
    public int inUse() {
        return maxConcurrentCalls - slots.availablePermits();
    }
}
