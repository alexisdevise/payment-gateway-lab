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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Replays the PSP call of payments left unresolved (the client never retried) with the PSP idempotency key of their
 * first attempt: the PSP returns the result it already produced, or executes the request if it never received it.
 * Exactly what a client retry would do, through the same {@link PspCalls}. Payments whose first attempt is older than
 * {@code maxAge} are never sent again: the PSP is asked for the status of that first attempt instead.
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
        for (PaymentTransaction payment : payments.findUnresolved(replayFrom, replayBefore, command.batchSize())) {
            outcomes.add(reconcile(payment, replayFrom));
        }
        // Too old to replay: never sent again, the PSP is asked what it did with the first attempt instead.
        for (PaymentTransaction payment : payments.findUnresolved(Instant.EPOCH, replayFrom, command.batchSize())) {
            outcomes.add(lookUp(payment));
        }
        return new ReconciliationReport(outcomes);
    }

    private Outcome reconcile(PaymentTransaction payment, Instant replayFrom) {
        OperationType operation = operationOf(payment); // before the PSP answer changes the aggregate
        boolean authorization = operation == OperationType.AUTHORIZATION;
        // updated_at moves on each client retry; the PSP key retention counts from the FIRST attempt.
        Instant firstAttempt = authorization ? payment.createdAt() : payment.pendingOperation().startedAt();
        if (!firstAttempt.isAfter(replayFrom)) {
            return lookUp(payment);
        }
        try {
            PspResponse response = authorization
                    ? pspCalls.authorize(payment, pspCalls.contractOf(payment))
                    : pspCalls.resumePending(payment);
            if (response instanceof PspResponse.Unavailable) {
                return outcome(payment, operation, Resolution.UNAVAILABLE, null); // nothing written, next run retries
            }
            payments.update(payment); // optimistic lock: version loaded before the PSP call
            Resolution resolution = response instanceof PspResponse.Approved ? Resolution.APPROVED : Resolution.DECLINED;
            return outcome(payment, operation, resolution, null);
        } catch (ConcurrentPaymentUpdateException lost) {
            return outcome(payment, operation, Resolution.CONCURRENT_UPDATE, null);
        } catch (RuntimeException e) {
            // One broken payment must not stop the batch. Class name only: messages are not ours to log.
            return outcome(payment, operation, Resolution.ERROR, e.getClass().getSimpleName());
        }
    }

    /**
     * No replay past max-age (a second refund could be executed): a status lookup with the same PSP key. A found
     * outcome is applied like a replayed one, NotFound gives the operation up (EXPIRED), Unsupported leaves it to a
     * human (MANUAL_REVIEW, reported on every run), Unavailable writes nothing.
     */
    private Outcome lookUp(PaymentTransaction payment) {
        OperationType operation = operationOf(payment);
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
            return outcome(payment, operation, resolution, null);
        } catch (ConcurrentPaymentUpdateException lost) {
            return outcome(payment, operation, Resolution.CONCURRENT_UPDATE, null);
        } catch (RuntimeException e) {
            return outcome(payment, operation, Resolution.ERROR, e.getClass().getSimpleName());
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
