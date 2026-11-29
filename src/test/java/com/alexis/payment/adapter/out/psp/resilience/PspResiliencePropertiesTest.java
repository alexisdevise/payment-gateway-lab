package com.alexis.payment.adapter.out.psp.resilience;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PspResiliencePropertiesTest {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Duration MAX_WAIT = Duration.ofMillis(50);

    @Test
    void accepts_the_documented_defaults() {
        assertThatCode(() -> new PspResilienceProperties(true, 20, 10, 50, WAIT, 3, 25, MAX_WAIT))
                .doesNotThrowAnyException();
    }

    @Test
    void rejects_inconsistent_values_when_enabled() {
        assertInvalid(new Values(0, 1, 50, WAIT, 3, 25, MAX_WAIT), "sliding-window-size");
        assertInvalid(new Values(20, 21, 50, WAIT, 3, 25, MAX_WAIT), "minimum-calls");
        assertInvalid(new Values(20, 0, 50, WAIT, 3, 25, MAX_WAIT), "minimum-calls");
        assertInvalid(new Values(20, 10, 0, WAIT, 3, 25, MAX_WAIT), "failure-rate-threshold");
        assertInvalid(new Values(20, 10, 101, WAIT, 3, 25, MAX_WAIT), "failure-rate-threshold");
        assertInvalid(new Values(20, 10, 50, Duration.ZERO, 3, 25, MAX_WAIT), "wait-in-open");
        assertInvalid(new Values(20, 10, 50, WAIT, 0, 25, MAX_WAIT), "half-open-calls");
        assertInvalid(new Values(20, 10, 50, WAIT, 3, 0, MAX_WAIT), "bulkhead-max-concurrent-calls");
        assertInvalid(new Values(20, 10, 50, WAIT, 3, 25, Duration.ofMillis(-1)), "bulkhead-max-wait");
    }

    @Test
    void not_validated_when_disabled() {
        assertThatCode(() -> new PspResilienceProperties(false, 0, 0, 0, null, 0, 0, null))
                .doesNotThrowAnyException();
    }

    private record Values(int window, int minCalls, int threshold, Duration waitInOpen, int halfOpen, int maxConcurrent,
                          Duration maxWait) {
    }

    private static void assertInvalid(Values v, String property) {
        assertThatThrownBy(() -> new PspResilienceProperties(true, v.window(), v.minCalls(), v.threshold(), v.waitInOpen(),
                v.halfOpen(), v.maxConcurrent(), v.maxWait()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payment.psp.resilience." + property);
    }
}
