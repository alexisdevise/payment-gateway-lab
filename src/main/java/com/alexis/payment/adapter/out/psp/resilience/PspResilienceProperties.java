package com.alexis.payment.adapter.out.psp.resilience;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * {@code payment.psp.resilience.*} (documented in application.yml): one {@link CircuitBreaker} and one
 * {@link Bulkhead} per PSP, same settings for every PSP. Validated at startup when enabled: a bad value fails the
 * boot, not the first payment.
 *
 * @param enabled                    {@code false}: the PSP is called directly (no breaker, no bulkhead, no
 *                                   {@code payment.psp.circuit.*} meter)
 * @param slidingWindowSize          last calls the failure rate is computed on
 * @param minimumCalls               no opening before this many calls in the window (1..sliding-window-size)
 * @param failureRateThreshold       percentage (1..100) of unknown outcomes (unavailable, exception) that opens the
 *                                   circuit; declines are business answers, never failures
 * @param waitInOpen                 how long the circuit stays open before trial calls
 * @param halfOpenCalls              trial calls in half-open; all must succeed to close
 * @param bulkheadMaxConcurrentCalls calls in flight to one PSP, per replica
 * @param bulkheadMaxWait            wait for a bulkhead slot before giving up (keep it short: it adds to the API
 *                                   latency and to {@code payment.psp.requests})
 */
@ConfigurationProperties(prefix = "payment.psp.resilience")
public record PspResilienceProperties(@DefaultValue("true") boolean enabled,
                                      @DefaultValue("20") int slidingWindowSize,
                                      @DefaultValue("10") int minimumCalls,
                                      @DefaultValue("50") int failureRateThreshold,
                                      @DefaultValue("30s") Duration waitInOpen,
                                      @DefaultValue("3") int halfOpenCalls,
                                      @DefaultValue("25") int bulkheadMaxConcurrentCalls,
                                      @DefaultValue("50ms") Duration bulkheadMaxWait) {

    public PspResilienceProperties {
        if (enabled) {
            if (slidingWindowSize < 1) {
                throw new IllegalArgumentException("payment.psp.resilience.sliding-window-size must be >= 1");
            }
            if (minimumCalls < 1 || minimumCalls > slidingWindowSize) {
                throw new IllegalArgumentException(
                        "payment.psp.resilience.minimum-calls must be in 1..sliding-window-size");
            }
            if (failureRateThreshold < 1 || failureRateThreshold > 100) {
                throw new IllegalArgumentException("payment.psp.resilience.failure-rate-threshold must be in 1..100");
            }
            if (waitInOpen == null || !waitInOpen.isPositive()) {
                throw new IllegalArgumentException("payment.psp.resilience.wait-in-open must be > 0");
            }
            if (halfOpenCalls < 1) {
                throw new IllegalArgumentException("payment.psp.resilience.half-open-calls must be >= 1");
            }
            if (bulkheadMaxConcurrentCalls < 1) {
                throw new IllegalArgumentException(
                        "payment.psp.resilience.bulkhead-max-concurrent-calls must be >= 1");
            }
            if (bulkheadMaxWait == null || bulkheadMaxWait.isNegative()) {
                throw new IllegalArgumentException("payment.psp.resilience.bulkhead-max-wait must be >= 0");
            }
        }
    }
}
