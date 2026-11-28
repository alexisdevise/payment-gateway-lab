package com.alexis.payment.adapter.in.scheduling;

import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconciliationReport;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Inbound adapter: the clock-driven trigger of {@link ReconcilePaymentsUseCase}. Runs on every replica; the use case
 * makes concurrent runs safe (optimistic lock, PSP idempotency keys), so no leader election is needed.
 *
 * <p>Logs payment ids, operation types and outcomes only: never amounts, tokens, PSP references or payloads.
 */
public class ReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    private final ReconcilePaymentsUseCase reconciliation;
    private final ReconcileCommand command;

    public ReconciliationScheduler(ReconcilePaymentsUseCase reconciliation, ReconciliationProperties properties) {
        this.reconciliation = reconciliation;
        // Validated once at startup: a bad threshold fails the boot, not every run.
        this.command = new ReconcileCommand(properties.minAge(), properties.maxAge(), properties.batchSize());
    }

    @Scheduled(initialDelayString = "${payment.reconciliation.initial-delay}",
            fixedDelayString = "${payment.reconciliation.fixed-delay}")
    public void run() {
        ReconciliationReport report = reconciliation.reconcile(command);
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
}
