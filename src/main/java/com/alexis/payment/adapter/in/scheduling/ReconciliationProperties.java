package com.alexis.payment.adapter.in.scheduling;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Objects;

/**
 * {@code payment.reconciliation.*} (defaults in application.yml). The job only runs with {@code enabled=true}, and
 * never in migrate-only mode (that context has no component scan, see {@code MigrateOnlyApplication}).
 *
 * @param initialDelay delay before the first run after startup
 * @param fixedDelay   pause between the end of a run and the start of the next one
 * @param minAge       a payment is only replayed once untouched for this long; keep it well above the PSP call timeout
 * @param maxAge       no replay once the first PSP attempt is older: keep it below the PSP idempotency-key retention
 * @param batchSize    payments replayed per run (and payments looked up per run)
 * @param lookupRetryBackoff  a replay or a PSP status lookup that gave nothing (PSP unavailable, error) is not repeated before
 * @param manualReviewBackoff a payment left to a human (PSP without lookup) is not reported again before
 */
@ConfigurationProperties(prefix = "payment.reconciliation")
public record ReconciliationProperties(boolean enabled, Duration initialDelay, Duration fixedDelay, Duration minAge,
                                       Duration maxAge, int batchSize, Duration lookupRetryBackoff,
                                       Duration manualReviewBackoff) {

    public ReconciliationProperties {
        Objects.requireNonNull(initialDelay, "payment.reconciliation.initial-delay");
        Objects.requireNonNull(fixedDelay, "payment.reconciliation.fixed-delay");
        Objects.requireNonNull(minAge, "payment.reconciliation.min-age");
        Objects.requireNonNull(maxAge, "payment.reconciliation.max-age");
        Objects.requireNonNull(lookupRetryBackoff, "payment.reconciliation.lookup-retry-backoff");
        Objects.requireNonNull(manualReviewBackoff, "payment.reconciliation.manual-review-backoff");
        if (fixedDelay.isNegative() || fixedDelay.isZero()) {
            throw new IllegalArgumentException("payment.reconciliation.fixed-delay must be > 0");
        }
    }
}
