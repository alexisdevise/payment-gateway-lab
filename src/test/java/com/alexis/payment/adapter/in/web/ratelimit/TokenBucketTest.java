package com.alexis.payment.adapter.in.web.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenBucketTest {

    private static final long SECOND = 1_000_000_000L;

    private final AtomicLong now = new AtomicLong(5 * SECOND);

    @Test
    void a_new_bucket_allows_a_burst_of_its_capacity_then_refuses() {
        TokenBucket bucket = new TokenBucket(3, 1, now::get);

        for (int i = 0; i < 3; i++) {
            assertThat(bucket.tryAcquire().allowed()).as("request %d", i).isTrue();
        }
        TokenBucket.Decision refused = bucket.tryAcquire();
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfterSeconds()).isEqualTo(1);
    }

    @Test
    void refills_lazily_at_the_configured_rate_without_exceeding_the_capacity() {
        TokenBucket bucket = new TokenBucket(2, 10, now::get);   // 1 token per 100 ms
        bucket.tryAcquire();
        bucket.tryAcquire();
        assertThat(bucket.tryAcquire().allowed()).isFalse();

        now.addAndGet(99_000_000L);
        assertThat(bucket.tryAcquire().allowed()).as("99 ms: not yet").isFalse();
        now.addAndGet(1_000_000L);
        assertThat(bucket.tryAcquire().allowed()).as("100 ms: one token").isTrue();
        assertThat(bucket.tryAcquire().allowed()).isFalse();

        now.addAndGet(3_600 * SECOND);   // an hour idle: full, not more
        assertThat(bucket.tryAcquire().allowed()).isTrue();
        assertThat(bucket.tryAcquire().allowed()).isTrue();
        assertThat(bucket.tryAcquire().allowed()).as("capped at the capacity").isFalse();
    }

    @Test
    void a_partial_refill_is_kept_between_calls() {
        TokenBucket bucket = new TokenBucket(1, 2, now::get);   // 1 token per 500 ms
        bucket.tryAcquire();
        for (int i = 0; i < 4; i++) {
            now.addAndGet(100_000_000L);
            assertThat(bucket.tryAcquire().allowed()).as("%d ms", (i + 1) * 100).isFalse();
        }
        now.addAndGet(100_000_000L);
        assertThat(bucket.tryAcquire().allowed()).as("5 x 100 ms = 500 ms: nothing lost to rounding").isTrue();
    }

    @Test
    void retry_after_is_always_one_second_with_the_minimum_refill_of_one_token_per_second() {
        // The ceiling and the minimum of 1 are guards: with at least 1 token per second, a missing token never takes
        // more than one second, so the value is 1 whatever the fraction left.
        TokenBucket bucket = new TokenBucket(1, 1, now::get);   // 1 token per second
        bucket.tryAcquire();

        assertThat(bucket.tryAcquire().retryAfterSeconds()).as("1 s left").isEqualTo(1);
        now.addAndGet(500_000_000L);
        assertThat(bucket.tryAcquire().retryAfterSeconds()).as("0.5 s left: rounded up, not 0").isEqualTo(1);
        now.addAndGet(499_999_999L);
        assertThat(bucket.tryAcquire().retryAfterSeconds()).as("1 ns left").isEqualTo(1);
    }

    @Test
    void retry_after_is_one_second_for_a_rate_whose_token_takes_a_fraction_of_a_second() {
        TokenBucket bucket = new TokenBucket(1, 3, now::get);   // 1 token per 333.33 ms
        bucket.tryAcquire();
        assertThat(bucket.tryAcquire().retryAfterSeconds()).isEqualTo(1);
    }

    @Test
    void refusals_are_logged_once_then_at_most_every_ten_seconds_with_the_suppressed_count() {
        TokenBucket bucket = new TokenBucket(1, 1, now::get);
        assertThat(bucket.tryAcquire().log()).as("allowed: nothing to log").isFalse();

        TokenBucket.Decision first = bucket.tryAcquire();
        assertThat(first.allowed()).isFalse();
        assertThat(first.log()).as("first refusal is logged").isTrue();
        assertThat(first.suppressed()).isZero();

        for (int i = 0; i < 20; i++) {
            now.addAndGet(100_000_000L);   // 2 s in total: tokens come back only if used, so keep draining
            bucket.tryAcquire();
        }
        TokenBucket.Decision flood = bucket.tryAcquire();
        assertThat(flood.log()).as("within 10 s: not logged").isFalse();

        // Count the refusals of one flood with a frozen clock: nothing refills, every call is refused.
        TokenBucket frozen = new TokenBucket(1, 1, now::get);
        frozen.tryAcquire();
        assertThat(frozen.tryAcquire().log()).isTrue();
        for (int i = 0; i < 50; i++) {
            assertThat(frozen.tryAcquire().log()).isFalse();
        }
        now.addAndGet(9_999_999_999L);
        // 9.99 s later one token is back: take it, then the next refusal is still inside the interval.
        assertThat(frozen.tryAcquire().allowed()).isTrue();
        assertThat(frozen.tryAcquire().log()).as("still inside the 10 s").isFalse();
        now.addAndGet(10_000_000_000L);
        frozen.tryAcquire();   // refilled one token again: allowed
        TokenBucket.Decision later = frozen.tryAcquire();
        assertThat(later.allowed()).isFalse();
        assertThat(later.log()).as("10 s after the last logged one").isTrue();
        assertThat(later.suppressed()).as("50 + 1 refusals were not logged").isEqualTo(51);
    }

    @Test
    void a_refused_call_takes_nothing() {
        TokenBucket bucket = new TokenBucket(1, 1, now::get);
        bucket.tryAcquire();
        for (int i = 0; i < 100; i++) {
            assertThat(bucket.tryAcquire().allowed()).isFalse();
        }
        now.addAndGet(SECOND);
        assertThat(bucket.tryAcquire().allowed()).as("refusals did not push the refill back").isTrue();
    }

    @Test
    void a_time_source_going_backwards_refills_nothing_and_resynchronizes() {
        TokenBucket bucket = new TokenBucket(1, 1, now::get);
        bucket.tryAcquire();

        now.addAndGet(-10 * SECOND);
        assertThat(bucket.tryAcquire().allowed()).isFalse();
        now.addAndGet(SECOND);
        assertThat(bucket.tryAcquire().allowed()).as("counted from the new reading").isTrue();
    }

    @Test
    void extreme_values_do_not_overflow() {
        TokenBucket bucket = new TokenBucket(TokenBucket.MAX_SETTING, TokenBucket.MAX_SETTING, now::get);
        for (int i = 0; i < 10; i++) {
            assertThat(bucket.tryAcquire().allowed()).isTrue();
        }
        now.set(Long.MAX_VALUE - 1);   // a gap of ~292 years: full, not a corrupted balance
        for (int i = 0; i < 10; i++) {
            assertThat(bucket.tryAcquire().allowed()).isTrue();
        }
    }

    @Test
    void rejects_invalid_settings() {
        assertThatThrownBy(() -> new TokenBucket(0, 1, now::get)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenBucket(1, 0, now::get)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenBucket(TokenBucket.MAX_SETTING + 1, 1, now::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenBucket(1, TokenBucket.MAX_SETTING + 1, now::get))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Frozen time (no refill): 64 threads fighting for 10 tokens must be granted exactly 10, never one more. */
    @Test
    void concurrent_callers_are_never_granted_more_than_the_capacity() throws Exception {
        int threads = 64;
        int perThread = 200;
        int capacity = 10;
        TokenBucket bucket = new TokenBucket(capacity, 1, now::get);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    start.await();
                    int granted = 0;
                    for (int i = 0; i < perThread; i++) {
                        if (bucket.tryAcquire().allowed()) {
                            granted++;
                        }
                    }
                    return granted;
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> result : results) {
                total += result.get(30, TimeUnit.SECONDS);
            }
            assertThat(total).isEqualTo(capacity);
        }
    }

    /** Time advancing while 32 threads call: grants never exceed capacity + elapsed x rate. */
    @Test
    void concurrent_callers_with_a_moving_clock_never_exceed_capacity_plus_refill() throws Exception {
        int capacity = 5;
        int rate = 1000;   // tokens per second
        TokenBucket bucket = new TokenBucket(capacity, rate, now::get);
        long startNanos = now.get();
        CountDownLatch start = new CountDownLatch(1);
        int threads = 32;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    start.await();
                    int granted = 0;
                    for (int i = 0; i < 500; i++) {
                        now.addAndGet(100_000L);   // 0.1 ms per call: 16000 calls = 1.6 s
                        if (bucket.tryAcquire().allowed()) {
                            granted++;
                        }
                    }
                    return granted;
                }));
            }
            start.countDown();
            long total = 0;
            for (Future<Integer> result : results) {
                total += result.get(30, TimeUnit.SECONDS);
            }
            double elapsedSeconds = (now.get() - startNanos) / (double) SECOND;
            assertThat(total).isLessThanOrEqualTo((long) Math.floor(capacity + elapsedSeconds * rate));
            assertThat(total).as("and the refill is really granted").isGreaterThan(capacity);
        }
    }
}
