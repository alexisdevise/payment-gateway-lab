package com.alexis.payment.adapter.out.psp.resilience;

import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.Permit;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.State;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.Transition;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The state machine, state by state, with a clock moved by hand. */
class CircuitBreakerTest {

    private static final Duration WAIT = Duration.ofSeconds(30);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-29T10:00:00Z"));
    private final List<Transition> transitions = new CopyOnWriteArrayList<>();

    /** Window 4, at least 4 calls, opens at 50 % of failures, 2 trial calls. */
    private final CircuitBreaker breaker = new CircuitBreaker(4, 4, 50, WAIT, 2, clock, transitions::add);

    @Test
    void stays_closed_below_the_minimum_number_of_calls_even_at_100_percent_failures() {
        fail(3);

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.tryAcquire()).isPresent();
    }

    @Test
    void opens_when_the_failure_rate_reaches_the_threshold_over_the_window() {
        succeed(2);
        fail(1);
        assertThat(breaker.state()).as("3 calls < minimum 4").isEqualTo(State.CLOSED);

        fail(1); // 2 failures / 4 calls = 50 %

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(transitions).containsExactly(new Transition(State.CLOSED, State.OPEN));
        assertThat(breaker.tryAcquire()).as("no call while open").isEmpty();
    }

    @Test
    void stays_closed_just_below_the_threshold() {
        succeed(3);
        fail(1); // 25 %

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void the_window_slides_old_outcomes_out() {
        fail(1);
        succeed(3); // F S S S: 25 %
        fail(1);    // S S S F: 25 %, the first failure left the window

        assertThat(breaker.state()).isEqualTo(State.CLOSED);

        fail(1);    // S S F F: 50 %
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void waits_in_open_then_lets_trial_calls_through_in_half_open() {
        open();

        clock.advance(WAIT.minusMillis(1));
        assertThat(breaker.tryAcquire()).isEmpty();
        assertThat(breaker.remainingOpen()).isEqualTo(Duration.ofMillis(1));

        clock.advance(Duration.ofMillis(1));
        assertThat(breaker.tryAcquire()).isPresent();
        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
        assertThat(breaker.remainingOpen()).isZero();
    }

    @Test
    void all_trials_successful_close_the_circuit_with_an_empty_window() {
        openThenWait();
        Permit first = breaker.tryAcquire().orElseThrow();
        Permit second = breaker.tryAcquire().orElseThrow();

        first.onSuccess();
        assertThat(breaker.state()).as("one trial left").isEqualTo(State.HALF_OPEN);
        second.onSuccess();

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(transitions).extracting(Transition::to)
                .containsExactly(State.OPEN, State.HALF_OPEN, State.CLOSED);
        fail(3);
        assertThat(breaker.state()).as("window emptied on close: 3 calls < minimum").isEqualTo(State.CLOSED);
        fail(1);
        assertThat(breaker.state()).as("and counting again: 4 failures out of 4").isEqualTo(State.OPEN);
    }

    @Test
    void one_failed_trial_reopens_for_a_full_wait() {
        openThenWait();
        Permit first = breaker.tryAcquire().orElseThrow();
        Permit second = breaker.tryAcquire().orElseThrow();

        first.onSuccess();
        second.onFailure();

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.remainingOpen()).isEqualTo(WAIT);
        assertThat(transitions).extracting(Transition::to)
                .containsExactly(State.OPEN, State.HALF_OPEN, State.OPEN);
    }

    @Test
    void no_more_trials_than_configured_until_one_is_released() {
        openThenWait();
        Permit first = breaker.tryAcquire().orElseThrow();
        breaker.tryAcquire().orElseThrow();

        assertThat(breaker.tryAcquire()).as("2 trial slots taken").isEmpty();

        first.release(); // not called (bulkhead full): slot given back, nothing recorded
        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
        assertThat(breaker.tryAcquire()).isPresent();
    }

    @Test
    void concurrent_callers_get_exactly_the_configured_number_of_trial_slots() throws Exception {
        openThenWait();
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger granted = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    if (breaker.tryAcquire().isPresent()) {
                        granted.incrementAndGet();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(granted).hasValue(2);
        assertThat(transitions).as("a single CLOSED->OPEN->HALF_OPEN path").extracting(Transition::to)
                .containsExactly(State.OPEN, State.HALF_OPEN);
    }

    @Test
    void a_late_result_of_a_call_granted_before_opening_is_ignored() {
        Permit slow = breaker.tryAcquire().orElseThrow(); // granted while CLOSED, ends after the circuit opened
        open();
        clock.advance(WAIT);
        Permit trial = breaker.tryAcquire().orElseThrow();

        slow.onFailure();
        assertThat(breaker.state()).as("stale failure does not re-open").isEqualTo(State.HALF_OPEN);
        trial.onSuccess();
        breaker.tryAcquire().orElseThrow().onSuccess();

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void a_permit_counts_once() {
        Permit permit = breaker.tryAcquire().orElseThrow();
        permit.onFailure();
        permit.onFailure();
        permit.onFailure();
        permit.onFailure();

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void rejects_invalid_settings() {
        assertThatThrownBy(() -> new CircuitBreaker(4, 5, 50, WAIT, 1, clock, t -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CircuitBreaker(4, 4, 0, WAIT, 1, clock, t -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CircuitBreaker(4, 4, 50, Duration.ZERO, 1, clock, t -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CircuitBreaker(4, 4, 50, WAIT, 0, clock, t -> { }))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ helpers

    private void open() {
        fail(4);
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    private void openThenWait() {
        open();
        clock.advance(WAIT);
    }

    private void fail(int calls) {
        for (int i = 0; i < calls; i++) {
            permit().onFailure();
        }
    }

    private void succeed(int calls) {
        for (int i = 0; i < calls; i++) {
            permit().onSuccess();
        }
    }

    private Permit permit() {
        Optional<Permit> permit = breaker.tryAcquire();
        assertThat(permit).as("permission while " + breaker.state()).isPresent();
        return permit.get();
    }

    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
