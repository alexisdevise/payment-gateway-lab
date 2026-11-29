package com.alexis.payment.adapter.out.psp.resilience;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Circuit breaker of ONE PSP, count-based. Hand-rolled on purpose (no Resilience4j in this lab): small enough to be
 * read in one go and tested state by state with a mutable {@link Clock}.
 *
 * <ul>
 *   <li>{@link State#CLOSED}: every call goes through; its outcome (success / failure) enters a sliding window of the
 *       last {@code windowSize} calls. Once the window holds at least {@code minimumCalls} outcomes and
 *       {@code failures * 100 >= failureRateThreshold * calls}, the circuit opens.</li>
 *   <li>{@link State#OPEN}: no call goes through for {@code waitInOpen}. The first permission asked after that moves
 *       the circuit to HALF_OPEN (no timer thread).</li>
 *   <li>{@link State#HALF_OPEN}: at most {@code halfOpenCalls} trial calls are let through (concurrent ones included);
 *       the others are rejected as if open. One failed trial re-opens the circuit at once (the PSP is still down, no
 *       reason to wait for the other trials); {@code halfOpenCalls} successful trials close it with an empty
 *       window.</li>
 * </ul>
 *
 * <p>A {@link Permit} belongs to the state it was granted in: a call granted while CLOSED that ends after the circuit
 * opened (a slow timeout) is ignored, so it can neither re-open a circuit nor count as a half-open trial.
 *
 * <p>Thread-safe: every state change is under the instance lock; the PSP call itself never is. The transition
 * listener is called under the lock: keep it short (a counter, a log line).
 */
public final class CircuitBreaker {

    public enum State { CLOSED, HALF_OPEN, OPEN }

    /** A state change, for meters and logs. */
    public record Transition(State from, State to) {
    }

    /**
     * Permission to call the PSP. Exactly one of {@link #onSuccess()}, {@link #onFailure()} or {@link #release()}
     * must be called once the call is over (or was not made); the next ones are ignored.
     */
    public final class Permit {
        private final long epoch;
        private boolean done;

        private Permit(long epoch) {
            this.epoch = epoch;
        }

        /** The PSP gave an answer (approved or declined: a business answer, not a failure). */
        public void onSuccess() {
            complete(this, Outcome.SUCCESS);
        }

        /** Unknown outcome (timeout, 5xx, network) or exception. */
        public void onFailure() {
            complete(this, Outcome.FAILURE);
        }

        /** The call was not made after all (bulkhead full): gives the half-open trial slot back, records nothing. */
        public void release() {
            complete(this, Outcome.NOT_CALLED);
        }
    }

    private enum Outcome { SUCCESS, FAILURE, NOT_CALLED }

    private final int windowSize;
    private final int minimumCalls;
    private final int failureRateThreshold;
    private final Duration waitInOpen;
    private final int halfOpenCalls;
    private final Clock clock;
    private final Consumer<Transition> listener;

    // Guarded by "this".
    private State state = State.CLOSED;
    /** Incremented on every transition: permits of an earlier state are stale. */
    private long epoch;
    private final boolean[] window;
    private int windowNext;
    private int windowCount;
    private int windowFailures;
    private Instant openedAt;
    private int trialsGranted;
    private int trialSuccesses;

    /**
     * @param windowSize           number of last calls the failure rate is computed on (CLOSED)
     * @param minimumCalls         no opening before the window holds this many calls (1..windowSize)
     * @param failureRateThreshold percentage of failures (1..100) at or above which the circuit opens
     * @param waitInOpen           time spent OPEN before trial calls are let through
     * @param halfOpenCalls        trial calls allowed in HALF_OPEN, all of which must succeed to close the circuit
     */
    public CircuitBreaker(int windowSize, int minimumCalls, int failureRateThreshold, Duration waitInOpen,
                          int halfOpenCalls, Clock clock, Consumer<Transition> listener) {
        if (windowSize < 1 || minimumCalls < 1 || minimumCalls > windowSize) {
            throw new IllegalArgumentException("Expected 1 <= minimumCalls <= windowSize");
        }
        if (failureRateThreshold < 1 || failureRateThreshold > 100) {
            throw new IllegalArgumentException("failureRateThreshold must be in 1..100");
        }
        if (waitInOpen == null || !waitInOpen.isPositive()) {
            throw new IllegalArgumentException("waitInOpen must be > 0");
        }
        if (halfOpenCalls < 1) {
            throw new IllegalArgumentException("halfOpenCalls must be >= 1");
        }
        this.windowSize = windowSize;
        this.minimumCalls = minimumCalls;
        this.failureRateThreshold = failureRateThreshold;
        this.waitInOpen = waitInOpen;
        this.halfOpenCalls = halfOpenCalls;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.window = new boolean[windowSize];
    }

    /** Empty when the PSP must not be called (OPEN, or every half-open trial slot taken). */
    public synchronized Optional<Permit> tryAcquire() {
        if (state == State.OPEN) {
            if (clock.instant().isBefore(openedAt.plus(waitInOpen))) {
                return Optional.empty();
            }
            moveTo(State.HALF_OPEN);
        }
        if (state == State.HALF_OPEN) {
            if (trialsGranted >= halfOpenCalls) {
                return Optional.empty();
            }
            trialsGranted++;
        }
        return Optional.of(new Permit(epoch));
    }

    /**
     * The current state as last computed: an OPEN circuit past its wait stays OPEN here until a permission is asked.
     */
    public synchronized State state() {
        return state;
    }

    /** Time left before trial calls are let through: zero unless OPEN. */
    public synchronized Duration remainingOpen() {
        if (state != State.OPEN) {
            return Duration.ZERO;
        }
        Duration left = Duration.between(clock.instant(), openedAt.plus(waitInOpen));
        return left.isNegative() ? Duration.ZERO : left;
    }

    private synchronized void complete(Permit permit, Outcome outcome) {
        if (permit.done) {
            return;
        }
        permit.done = true;
        if (permit.epoch != epoch) {
            return; // granted in an earlier state
        }
        switch (state) {
            case CLOSED -> {
                if (outcome != Outcome.NOT_CALLED) {
                    record(outcome == Outcome.FAILURE);
                }
            }
            case HALF_OPEN -> {
                switch (outcome) {
                    case FAILURE -> moveTo(State.OPEN);
                    case SUCCESS -> {
                        trialSuccesses++;
                        if (trialSuccesses >= halfOpenCalls) {
                            moveTo(State.CLOSED);
                        }
                    }
                    case NOT_CALLED -> trialsGranted--;
                }
            }
            case OPEN -> {
                // No permit is granted while OPEN: unreachable with a current epoch.
            }
        }
    }

    private void record(boolean failure) {
        if (windowCount == windowSize) {
            if (window[windowNext]) {
                windowFailures--;
            }
        } else {
            windowCount++;
        }
        window[windowNext] = failure;
        if (failure) {
            windowFailures++;
        }
        windowNext = (windowNext + 1) % windowSize;
        if (windowCount >= minimumCalls && windowFailures * 100L >= (long) failureRateThreshold * windowCount) {
            moveTo(State.OPEN);
        }
    }

    private void moveTo(State next) {
        State previous = state;
        state = next;
        epoch++;
        switch (next) {
            case OPEN -> openedAt = clock.instant();
            case HALF_OPEN -> {
                trialsGranted = 0;
                trialSuccesses = 0;
            }
            case CLOSED -> {
                windowNext = 0;
                windowCount = 0;
                windowFailures = 0;
            }
        }
        listener.accept(new Transition(previous, next));
    }
}
