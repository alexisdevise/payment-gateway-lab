package com.alexis.payment.application;

import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentStatus;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.out.PaymentRepositoryPort;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspLookup;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.alexis.payment.domain.port.out.PspContractPort;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Replays the PSP call of payments left unresolved (the client never retried) with the PSP idempotency key of their
 * first attempt: the PSP returns the result it already produced, or executes the request if it never received it.
 * Exactly what a client retry would do, through the same {@link PspCalls}. Payments whose first attempt is older than
 * {@code maxAge} are never sent again: the PSP is asked for the status of that first attempt instead.
 *
 * <p>A replay or a lookup that resolves nothing defers the payment ({@code retryBackoff} / {@code manualReviewBackoff});
 * the deferral is job metadata, written without touching the aggregate or its version. Without it, payments the PSP
 * keeps answering "unavailable" for (a request it rejects, or a PSP down with its circuit open) would be replayed
 * first on every run, starving the others and re-opening the circuit breaker of the PSP for every merchant.
 *
 * <p>No claim of its own: the payment is saved with the version loaded before the PSP call, so if a client retry or
 * another replica got there first the save fails ({@link ConcurrentPaymentUpdateException}) and the payment is
 * skipped. Duplicate PSP calls between replicas are harmless: same key, same answer. See docs/adr/0004.
 */
public class ReconciliationService implements ReconcilePaymentsUseCase {

    private final PaymentRepositoryPort payments;
    private final PspCalls pspCalls;
    private final Clock clock;

    public ReconciliationService(PaymentRepositoryPort payments, PspContractPort contracts, PspAdapterPort psp,
                                 Clock clock) {
        this.payments = payments;
        this.pspCalls = new PspCalls(contracts, psp, clock);
        this.clock = clock;
    }

    @Override
    public ReconciliationReport reconcile(ReconcileCommand command) {
        Instant now = clock.instant();
        Instant replayBefore = now.minus(command.minAge());
        Instant replayFrom = now.minus(command.maxAge());

        List<Outcome> outcomes = new ArrayList<>();
        for (PaymentTransaction payment : payments.findUnresolved(replayFrom, replayBefore, now, command.batchSize())) {
            outcomes.add(reconcile(payment, replayFrom, command));
        }
        // Too old to replay: never sent again, the PSP is asked what it did with the first attempt instead. Payments
        // deferred by a fruitless lookup are skipped until due, so they cannot fill every batch.
        for (PaymentTransaction payment : payments.findUnresolved(Instant.EPOCH, replayFrom, now, command.batchSize())) {
            outcomes.add(lookUp(payment, command));
        }
        return new ReconciliationReport(outcomes, payments.countStale(replayFrom));
    }

    private Outcome reconcile(PaymentTransaction payment, Instant replayFrom, ReconcileCommand command) {
        OperationType operation = operationOf(payment); // before the PSP answer changes the aggregate
        boolean authorization = operation == OperationType.AUTHORIZATION;
        // updated_at moves on each client retry; the PSP key retention counts from the FIRST attempt.
        Instant firstAttempt = authorization ? payment.createdAt() : payment.pendingOperation().startedAt();
        if (!firstAttempt.isAfter(replayFrom)) {
            return lookUp(payment, command);
        }
        try {
            PspResponse response = authorization
                    ? pspCalls.authorize(payment, pspCalls.contractOf(payment))
                    : pspCalls.resumePending(payment);
            if (response instanceof PspResponse.Unavailable) {
                // Payment unchanged; deferred (job metadata only) so the same rows cannot head every batch and keep
                // hitting a PSP that rejects them or keep re-tripping its circuit breaker.
                defer(payment, command.retryBackoff());
                return outcome(payment, operation, Resolution.UNAVAILABLE, null);
            }
            payments.update(payment); // optimistic lock: version loaded before the PSP call
            Resolution resolution = response instanceof PspResponse.Approved ? Resolution.APPROVED : Resolution.DECLINED;
            return outcome(payment, operation, resolution, null);
        } catch (ConcurrentPaymentUpdateException lost) {
            return outcome(payment, operation, Resolution.CONCURRENT_UPDATE, null);
        } catch (RuntimeException e) {
            // One broken payment must not stop the batch. Class name only: messages are not ours to log.
            defer(payment, command.retryBackoff());
            return outcome(payment, operation, Resolution.ERROR, e.getClass().getSimpleName());
        }
    }

    /**
     * No replay past max-age (a second refund could be executed): a status lookup with the same PSP key. A found
     * outcome is applied like a replayed one, NotFound gives the operation up (EXPIRED), Unsupported leaves it to a
     * human (MANUAL_REVIEW), Unavailable writes nothing. A lookup that resolved nothing (UNAVAILABLE, MANUAL_REVIEW,
     * ERROR) defers the payment (job metadata only, see {@link PaymentRepositoryPort#deferLookup}), so the next runs
     * look up the payments behind it instead of asking the PSP the same question every minute.
     */
    private Outcome lookUp(PaymentTransaction payment, ReconcileCommand command) {
        OperationType operation = operationOf(payment);
        Outcome outcome;
        try {
            Resolution resolution = switch (pspCalls.lookUp(payment)) {
                case PspLookup.Found found -> found.outcome() instanceof PspResponse.Approved
                        ? Resolution.APPROVED : Resolution.DECLINED;
                case PspLookup.NotFound ignored -> Resolution.EXPIRED;
                case PspLookup.Unavailable ignored -> Resolution.UNAVAILABLE;
                case PspLookup.Unsupported ignored -> Resolution.MANUAL_REVIEW;
            };
            if (resolution != Resolution.UNAVAILABLE && resolution != Resolution.MANUAL_REVIEW) {
                payments.update(payment); // optimistic lock: version loaded before the lookup
            }
            outcome = outcome(payment, operation, resolution, null);
        } catch (ConcurrentPaymentUpdateException lost) {
            return outcome(payment, operation, Resolution.CONCURRENT_UPDATE, null);
        } catch (RuntimeException e) {
            outcome = outcome(payment, operation, Resolution.ERROR, e.getClass().getSimpleName());
        }
        switch (outcome.resolution()) {
            case UNAVAILABLE, ERROR -> defer(payment, command.retryBackoff());
            case MANUAL_REVIEW -> defer(payment, command.manualReviewBackoff());
            default -> {
                // Resolved (or changed by someone else): nothing to defer.
            }
        }
        return outcome;
    }

    private void defer(PaymentTransaction payment, Duration backoff) {
        try {
            payments.deferLookup(payment.id(), clock.instant().plus(backoff));
        } catch (RuntimeException e) {
            // Best effort: without it the payment is only asked again on the next run, as before.
        }
    }

    private static Outcome outcome(PaymentTransaction payment, OperationType operation, Resolution resolution,
                                   String error) {
        return new Outcome(payment.id(), operation, resolution, error);
    }

    /** An INITIATED payment never has a pending follow-up (a follow-up needs an authorized payment). */
    private static OperationType operationOf(PaymentTransaction payment) {
        return payment.status() == PaymentStatus.INITIATED || payment.pendingOperation() == null
                ? OperationType.AUTHORIZATION
                : payment.pendingOperation().type();
    }
}
