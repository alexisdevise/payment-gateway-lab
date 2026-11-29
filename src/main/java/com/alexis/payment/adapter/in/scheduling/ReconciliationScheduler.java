package com.alexis.payment.adapter.in.scheduling;

import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconciliationReport;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Inbound adapter: the clock-driven trigger of {@link ReconcilePaymentsUseCase}. Runs on every replica; the use case
 * makes concurrent runs safe (optimistic lock, PSP idempotency keys), so no leader election is needed.
 *
 * <p>Logs payment ids, operation types and outcomes only: never amounts, tokens, PSP references or payloads.
 *
 * <p>Meters (Prometheus names in parentheses), tags are bounded sets only (no payment id):
 * <ul>
 *   <li>{@value #RUNS} ({@code payment_reconciliation_runs_seconds_*}), timer, tag {@code result} (success, error);</li>
 *   <li>{@value #OUTCOMES} ({@code payment_reconciliation_outcomes_total}), counter, tags {@code operation}
 *       (AUTHORIZATION, CAPTURE, VOID, REFUND) and {@code resolution};</li>
 *   <li>{@value #MANUAL_REVIEW} ({@code payment_reconciliation_manual_review_payments}), gauge, payments reported for
 *       manual review by the last run only: capped by the batch size, and each one is reported again only every
 *       {@code manual-review-backoff}, so most runs show 0. A trace of the last run, not a backlog: alert on
 *       {@value #STALE};</li>
 *   <li>{@value #STALE} ({@code payment_reconciliation_stale_payments}), gauge, every unresolved payment past
 *       {@code max-age} at the end of the last successful run (count query, deferred ones included, not capped by the
 *       batch size): the backlog left to lookups or to a human;</li>
 *   <li>{@value #LAST_SUCCESS} ({@code payment_reconciliation_last_success_seconds}), gauge, epoch second of the end
 *       of the last successful run, 0 before the first one: alert when it stops moving.</li>
 * </ul>
 */
public class ReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    public static final String RUNS = "payment.reconciliation.runs";
    public static final String OUTCOMES = "payment.reconciliation.outcomes";
    public static final String MANUAL_REVIEW = "payment.reconciliation.manual.review.payments";
    public static final String STALE = "payment.reconciliation.stale.payments";
    public static final String LAST_SUCCESS = "payment.reconciliation.last.success";

    private final ReconcilePaymentsUseCase reconciliation;
    private final ReconcileCommand command;
    private final MeterRegistry registry;
    private final Clock clock;
    private final AtomicLong manualReview = new AtomicLong();
    private final AtomicLong stale = new AtomicLong();
    private final AtomicLong lastSuccessEpochSecond = new AtomicLong();

    public ReconciliationScheduler(ReconcilePaymentsUseCase reconciliation, ReconciliationProperties properties,
                                   MeterRegistry registry, Clock clock) {
        this.reconciliation = reconciliation;
        // Validated once at startup: a bad threshold fails the boot, not every run.
        this.command = new ReconcileCommand(properties.minAge(), properties.maxAge(), properties.batchSize(),
                properties.lookupRetryBackoff(), properties.manualReviewBackoff());
        this.registry = registry;
        this.clock = clock;
        Gauge.builder(MANUAL_REVIEW, manualReview, AtomicLong::get)
                .description("Payments reported for manual review by the last reconciliation run")
                .register(registry);
        Gauge.builder(STALE, stale, AtomicLong::get)
                .description("Unresolved payments past max-age at the end of the last successful reconciliation run")
                .register(registry);
        Gauge.builder(LAST_SUCCESS, lastSuccessEpochSecond, AtomicLong::get)
                .description("End of the last successful reconciliation run, epoch seconds")
                .baseUnit("seconds")
                .register(registry);
    }

    @Scheduled(initialDelayString = "${payment.reconciliation.initial-delay}",
            fixedDelayString = "${payment.reconciliation.fixed-delay}")
    public void run() {
        Timer.Sample sample = Timer.start(registry);
        ReconciliationReport report;
        try {
            report = reconciliation.reconcile(command);
        } catch (RuntimeException e) {
            sample.stop(runTimer("error"));
            // Class name only: a JDBC / Hibernate message may quote SQL parameters. Rethrown so the scheduler sees a
            // failed run (the next run is still scheduled); note its default error handler logs the exception too.
            log.error("Reconciliation run failed: {}", e.getClass().getSimpleName());
            throw e;
        }
        sample.stop(runTimer("success"));
        lastSuccessEpochSecond.set(clock.instant().getEpochSecond());
        manualReview.set(report.count(Resolution.MANUAL_REVIEW));
        stale.set(report.stalePayments());
        for (Outcome outcome : report.outcomes()) {
            Counter.builder(OUTCOMES)
                    .description("Payments handled by the reconciliation job, by resolution")
                    .tag("operation", outcome.operation().name())
                    .tag("resolution", outcome.resolution().name())
                    .register(registry)
                    .increment();
        }
        for (Outcome outcome : report.outcomes()) {
            switch (outcome.resolution()) {
                case MANUAL_REVIEW -> log.warn("Reconciliation: payment {} {} needs manual review (too old to replay, "
                        + "no PSP status lookup)", outcome.paymentId(), outcome.operation());
                case EXPIRED -> log.warn("Reconciliation: payment {} {} given up, never processed by the PSP",
                        outcome.paymentId(), outcome.operation());
                case ERROR -> log.warn("Reconciliation: payment {} {} failed: {}",
                        outcome.paymentId(), outcome.operation(), outcome.error());
                default -> log.info("Reconciliation: payment {} {} -> {}",
                        outcome.paymentId(), outcome.operation(), outcome.resolution());
            }
        }
        if (!report.outcomes().isEmpty()) {
            log.info("Reconciliation run: {} approved, {} declined, {} unavailable, {} concurrent, {} expired, "
                            + "{} manual review, {} error", report.count(Resolution.APPROVED),
                    report.count(Resolution.DECLINED), report.count(Resolution.UNAVAILABLE),
                    report.count(Resolution.CONCURRENT_UPDATE), report.count(Resolution.EXPIRED),
                    report.count(Resolution.MANUAL_REVIEW), report.count(Resolution.ERROR));
        }
    }

    private Timer runTimer(String result) {
        return Timer.builder(RUNS).description("Reconciliation runs").tag("result", result).register(registry);
    }
}
