package com.alexis.payment.adapter.out.psp.resilience;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BulkheadTest {

    @Test
    void full_after_max_concurrent_calls_then_free_again_on_release() {
        Bulkhead bulkhead = new Bulkhead(2, Duration.ZERO);

        assertThat(bulkhead.tryAcquire()).isTrue();
        assertThat(bulkhead.tryAcquire()).isTrue();
        assertThat(bulkhead.tryAcquire()).as("full").isFalse();
        assertThat(bulkhead.inUse()).isEqualTo(2);

        bulkhead.release();
        assertThat(bulkhead.tryAcquire()).isTrue();
    }

    @Test
    void waits_at_most_max_wait_for_a_slot() {
        Bulkhead bulkhead = new Bulkhead(1, Duration.ofMillis(100));
        bulkhead.tryAcquire();

        long start = System.nanoTime();
        assertThat(bulkhead.tryAcquire()).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(80), Duration.ofSeconds(5));
    }

    @Test
    void an_interrupted_wait_gives_up_and_keeps_the_interrupt_flag() {
        Bulkhead bulkhead = new Bulkhead(1, Duration.ofSeconds(10));
        bulkhead.tryAcquire();

        Thread.currentThread().interrupt();
        try {
            assertThat(bulkhead.tryAcquire()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void rejects_invalid_settings() {
        assertThatThrownBy(() -> new Bulkhead(0, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Bulkhead(1, Duration.ofMillis(-1))).isInstanceOf(IllegalArgumentException.class);
    }
}
