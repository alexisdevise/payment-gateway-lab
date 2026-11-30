package com.alexis.payment.application;

import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DuplicatePspEventException;
import com.alexis.payment.domain.exception.NoPspContractException;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentOperation;
import com.alexis.payment.domain.model.PaymentStatus;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PendingOperation;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase;
import com.alexis.payment.domain.port.out.PaymentRepositoryPort;
import com.alexis.payment.domain.port.out.PspAdapterPort.AuthorizationRequest;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.alexis.payment.domain.port.out.PspContractPort;
import com.alexis.payment.domain.port.out.PspEventLogPort;
import com.alexis.payment.domain.port.out.PspEventLogPort.ProcessedEvent;
import com.alexis.payment.domain.port.out.UnscopedPaymentLookupPort;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * Applies a signed PSP event (docs/adr/0008) to the payment it belongs to, trusting our own records only.
 *
 * <p>The payment is found from the PSP idempotency key the PSP echoes (it starts with our payment id; the only use of
 * the unscoped {@link UnscopedPaymentLookupPort}), then the event
 * must match ALL of: the payment's PSP, the PSP account the payment was sent on, the key we build for that operation
 * (type, capture amount, refund key), the amount and currency. Only an event whose key is the key of what is pending
 * (the authorization of an INITIATED payment, else the claimed capture / void / refund) is applied, through
 * {@link PspOutcomes}: the same transitions as a synchronous answer or a reconciliation replay. Anything else changes
 * nothing; an outcome that contradicts what we recorded is a CONFLICT (never an overwrite).
 *
 * <p>No PSP call here. The event record and the payment save are one transaction ({@link PspEventLogPort#record}):
 * a lost optimistic lock (client retry, reconciliation) leaves the event unrecorded; it is evaluated again once on
 * the fresh payment, then the exception goes up and the endpoint asks the PSP to redeliver.
 */
public class PspEventService implements HandlePspEventUseCase {

    /** First evaluation + one retry on a lost optimistic lock. */
    static final int ATTEMPTS = 2;

    private final PaymentRepositoryPort payments;
    private final UnscopedPaymentLookupPort lookup;
    private final PspEventLogPort events;
    private final PspContractPort contracts;
    private final PspOutcomes outcomes;
    private final Clock clock;

    public PspEventService(PaymentRepositoryPort payments, UnscopedPaymentLookupPort lookup, PspEventLogPort events,
                           PspContractPort contracts, Clock clock) {
        this.payments = payments;
        this.lookup = lookup;
        this.events = events;
        this.contracts = contracts;
        this.outcomes = new PspOutcomes(clock);
        this.clock = clock;
    }

    @Override
    public Result handle(PspEvent event) {
        if (events.exists(event.pspCode(), event.eventId())) {
            return new Result(Outcome.DUPLICATE, null, null);
        }
        for (int attempt = 1; ; attempt++) {
            Decision decision = decide(event);
            PaymentTransaction changed = decision.outcome() == Outcome.APPLIED ? decision.payment() : null;
            try {
                events.record(new ProcessedEvent(event.pspCode(), event.eventId(), decision.paymentId(),
                        decision.outcome().name(), decision.reason(), clock.instant()), changed);
                return new Result(decision.outcome(), decision.reason(), decision.paymentId());
            } catch (DuplicatePspEventException concurrentDelivery) {
                return new Result(Outcome.DUPLICATE, null, null);
            } catch (ConcurrentPaymentUpdateException lost) {
                if (attempt >= ATTEMPTS) {
                    throw lost;
                }
                // Someone resolved or claimed the payment meanwhile: evaluate the event again on its new state.
            }
        }
    }

    private Decision decide(PspEvent event) {
        PaymentId id = paymentIdOf(event.pspIdempotencyKey());
        if (id == null) {
            return Decision.ignored(Reason.UNKNOWN_REFERENCE, null);
        }
        Optional<PaymentTransaction> found = lookup.findById(id);
        if (found.isEmpty()) {
            return Decision.ignored(Reason.UNKNOWN_PAYMENT, null);
        }
        PaymentTransaction payment = found.get();
        if (!payment.pspCode().equals(event.pspCode())) {
            return Decision.ignored(Reason.PSP_MISMATCH, payment);
        }
        if (!event.merchantAccountRef().equals(accountOf(payment))) {
            return Decision.ignored(Reason.ACCOUNT_MISMATCH, payment);
        }
        IdempotencyKey refundKey = event.operation() == OperationType.REFUND ? refundKeyOf(id, event) : null;
        if (!event.pspIdempotencyKey().equals(keyOf(id, event, refundKey))) {
            return Decision.ignored(Reason.REFERENCE_MISMATCH, payment);
        }
        if (!event.amount().currency().equals(payment.amount().currency())) {
            return Decision.ignored(Reason.AMOUNT_MISMATCH, payment);
        }

        boolean initiated = payment.status() == PaymentStatus.INITIATED;
        PendingOperation pending = payment.pendingOperation();
        String pendingKey = initiated ? AuthorizationRequest.pspIdempotencyKey(id)
                : pending != null ? PspCalls.pspIdempotencyKey(id, pending) : null;
        if (event.pspIdempotencyKey().equals(pendingKey)) {
            Money expected = initiated ? payment.amount() : pending.amount();
            if (!event.amount().equals(expected)) {
                return Decision.ignored(Reason.AMOUNT_MISMATCH, payment);
            }
            if (initiated) {
                outcomes.applyAuthorization(payment, event.outcome());
            } else {
                outcomes.applyPending(payment, pending, event.outcome());
            }
            return new Decision(Outcome.APPLIED, null, payment);
        }
        return againstRecords(payment, event, refundKey);
    }

    /**
     * Not pending: compare with what we recorded for that operation. {@code recorded}: TRUE approved here, FALSE
     * declined here, null nothing recorded (or only a decline we cannot tell from "never sent", for capture / void).
     */
    private Decision againstRecords(PaymentTransaction payment, PspEvent event, IdempotencyKey refundKey) {
        Optional<PaymentOperation> refund = event.operation() == OperationType.REFUND
                ? payments.findOperation(payment.id(), refundKey).filter(op -> op.type() == OperationType.REFUND)
                : Optional.empty();
        Money expected = switch (event.operation()) {
            case AUTHORIZATION, VOID -> payment.amount();
            case CAPTURE -> event.amount(); // part of the key, already checked
            case REFUND -> refund.map(PaymentOperation::amount).orElse(event.amount());
        };
        if (!event.amount().equals(expected)) {
            return Decision.ignored(Reason.AMOUNT_MISMATCH, payment);
        }
        PaymentStatus status = payment.status();
        Boolean recorded = switch (event.operation()) {
            case AUTHORIZATION -> status != PaymentStatus.FAILED; // not INITIATED here: that one is pending
            case CAPTURE -> (status == PaymentStatus.CAPTURED || status == PaymentStatus.REFUNDED)
                    && payment.capturedAmount().equals(event.amount()) ? Boolean.TRUE : null;
            case VOID -> status == PaymentStatus.VOIDED ? Boolean.TRUE : null;
            case REFUND -> refund.map(PaymentOperation::succeeded).orElse(null);
        };
        if (recorded == null) {
            // Money moved at the PSP and nothing here says so: a human must look. A decline changes nothing.
            return event.approved() ? Decision.conflict(Reason.APPROVED_NOT_RECORDED, payment)
                    : Decision.ignored(Reason.NOT_PENDING, payment);
        }
        if (recorded != event.approved()) {
            return Decision.conflict(Reason.OUTCOME_MISMATCH, payment);
        }
        if (event.operation() == OperationType.AUTHORIZATION && event.outcome() instanceof PspResponse.Approved approved
                && !approved.reference().equals(payment.pspReference())) {
            // Approved twice, under two PSP references: two authorizations at the PSP for one payment here.
            return Decision.conflict(Reason.OUTCOME_MISMATCH, payment);
        }
        return Decision.ignored(Reason.ALREADY_RESOLVED, payment);
    }

    /** The account the payment was sent on (stored with it; the merchant's contract for rows older than V3). */
    private String accountOf(PaymentTransaction payment) {
        try {
            return PspCalls.contractOf(contracts, payment).merchantAccountRef();
        } catch (NoPspContractException e) {
            return null;
        }
    }

    /** The key we build for the event's operation on this payment, or null if the event cannot be ours. */
    private static String keyOf(PaymentId id, PspEvent event, IdempotencyKey refundKey) {
        if (event.operation() == OperationType.AUTHORIZATION) {
            return AuthorizationRequest.pspIdempotencyKey(id);
        }
        if (event.operation() == OperationType.REFUND && refundKey == null) {
            return null;
        }
        return PspCalls.pspIdempotencyKey(id,
                new PendingOperation(event.operation(), event.amount(), refundKey, event.occurredAt()));
    }

    /** {@code <paymentId>:refund:<client key>} -> the client key, else null. */
    private static IdempotencyKey refundKeyOf(PaymentId id, PspEvent event) {
        String prefix = id + ":refund:";
        if (!event.pspIdempotencyKey().startsWith(prefix)) {
            return null;
        }
        try {
            return new IdempotencyKey(event.pspIdempotencyKey().substring(prefix.length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Our payment id, from the start of a key the application built; {@code null} for anything else. */
    static PaymentId paymentIdOf(String key) {
        int end = key.indexOf(':');
        if (end < 0) {
            return null;
        }
        String prefix = key.substring(0, end);
        try {
            // Canonical text only (36 lowercase chars): what PaymentId.toString() produced when the key was built.
            PaymentId id = new PaymentId(UUID.fromString(prefix));
            return id.toString().equals(prefix) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private record Decision(Outcome outcome, String reason, PaymentTransaction payment) {
        static Decision ignored(String reason, PaymentTransaction payment) {
            return new Decision(Outcome.IGNORED, reason, payment);
        }

        static Decision conflict(String reason, PaymentTransaction payment) {
            return new Decision(Outcome.CONFLICT, reason, payment);
        }

        PaymentId paymentId() {
            return payment == null ? null : payment.id();
        }
    }
}
