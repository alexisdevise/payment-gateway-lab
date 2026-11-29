package com.alexis.payment.application;

import com.alexis.payment.domain.exception.NoPspContractException;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentStatus;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PendingOperation;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import com.alexis.payment.domain.port.out.PspAdapterPort.AuthorizationRequest;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspLookup;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.alexis.payment.domain.port.out.PspContractPort;

import java.time.Clock;

/**
 * The PSP call of an unresolved payment and how its answer changes the aggregate, shared by {@link PaymentService}
 * (first attempt or client retry) and {@link ReconciliationService} (replay by the job), so that both send exactly
 * the same request with exactly the same PSP idempotency key.
 *
 * <p>A final answer (Approved / Declined) is applied to the aggregate but NOT saved: the caller saves it with the
 * version it loaded (optimistic lock). Unavailable changes nothing.
 */
final class PspCalls {

    private final PspContractPort contracts;
    private final PspAdapterPort psp;
    private final Clock clock;

    PspCalls(PspContractPort contracts, PspAdapterPort psp, Clock clock) {
        this.contracts = contracts;
        this.psp = psp;
        this.clock = clock;
    }

    /** Authorization of an INITIATED payment. The PSP key is {@link AuthorizationRequest#pspIdempotencyKey()}. */
    PspResponse authorize(PaymentTransaction payment, PspContract contract) {
        if (payment.status() != PaymentStatus.INITIATED) {
            throw new IllegalStateException("Payment " + payment.id() + " is not INITIATED");
        }
        PspResponse response = psp.authorize(new AuthorizationRequest(contract, payment.id(), payment.merchantId(),
                payment.idempotencyKey(), payment.amount(), payment.pspToken(), payment.encryptedPayload()));
        applyAuthorization(payment, response);
        return response;
    }

    /** Capture / void / refund claimed on the payment ({@link PaymentTransaction#pendingOperation()}). */
    PspResponse resumePending(PaymentTransaction payment) {
        PendingOperation pending = payment.pendingOperation();
        if (pending == null) {
            throw new IllegalStateException("No pending operation on payment " + payment.id());
        }
        PspContract contract = contractOf(payment);
        String key = pspIdempotencyKey(payment.id(), pending);
        PspResponse response = switch (pending.type()) {
            case CAPTURE -> psp.capture(contract, payment.pspReference(), pending.amount(), key);
            case VOID -> psp.voidAuthorization(contract, payment.pspReference(), key);
            case REFUND -> psp.refund(contract, payment.pspReference(), pending.amount(), key);
            case AUTHORIZATION -> throw new IllegalStateException("An authorization is never pending");
        };
        applyPending(payment, pending, response);
        return response;
    }

    /**
     * Payment too old to be replayed: asks the PSP what it did with the PSP idempotency key of the first attempt and
     * applies the answer. A final outcome goes through the same transitions as a replay; {@code NotFound} gives the
     * operation up ({@link PaymentTransaction#expireAuthorization}, {@link PaymentTransaction#abandonPendingOperation});
     * Unavailable / Unsupported change nothing. Not saved, like the other calls.
     */
    PspLookup lookUp(PaymentTransaction payment) {
        boolean authorization = payment.status() == PaymentStatus.INITIATED;
        PendingOperation pending = payment.pendingOperation();
        if (!authorization && pending == null) {
            throw new IllegalStateException("Payment " + payment.id() + " is not unresolved");
        }
        String key = authorization
                ? AuthorizationRequest.pspIdempotencyKey(payment.id())
                : pspIdempotencyKey(payment.id(), pending);
        PspLookup lookup = psp.lookup(contractOf(payment), key);
        switch (lookup) {
            case PspLookup.Found found -> {
                if (authorization) {
                    applyAuthorization(payment, found.outcome());
                } else {
                    applyPending(payment, pending, found.outcome());
                }
            }
            case PspLookup.NotFound ignored -> {
                if (authorization) {
                    payment.expireAuthorization(clock.instant());
                } else {
                    payment.abandonPendingOperation(clock.instant());
                }
            }
            case PspLookup.Unavailable ignored -> {
                // Nothing learned: asked again on the next run.
            }
            case PspLookup.Unsupported ignored -> {
                // Left to a human.
            }
        }
        return lookup;
    }

    private void applyAuthorization(PaymentTransaction payment, PspResponse response) {
        switch (response) {
            case PspResponse.Approved approved -> payment.markAuthorized(approved.reference(), clock.instant());
            case PspResponse.Declined declined -> payment.markAuthorizationDeclined(declined.reasonCode(), clock.instant());
            case PspResponse.Unavailable ignored -> {
                // Outcome unknown: the payment stays INITIATED.
            }
        }
    }

    private void applyPending(PaymentTransaction payment, PendingOperation pending, PspResponse response) {
        switch (response) {
            case PspResponse.Approved approved -> {
                switch (pending.type()) {
                    case CAPTURE -> payment.capture(pending.amount(), approved.reference(), clock.instant());
                    case VOID -> payment.voidAuthorization(approved.reference(), clock.instant());
                    case REFUND -> payment.refund(pending.amount(), approved.reference(), pending.idempotencyKey(),
                            clock.instant());
                    case AUTHORIZATION -> throw new IllegalStateException("An authorization is never pending");
                }
            }
            case PspResponse.Declined declined -> payment.recordDeclinedOperation(pending.type(), pending.amount(),
                    declined.reasonCode(), pending.idempotencyKey(), clock.instant());
            case PspResponse.Unavailable ignored -> {
                // Outcome unknown: the claim stays, to be resumed by the same request or by reconciliation.
            }
        }
    }

    /**
     * Contract a payment was authorized with: follow-ups, retries and lookups must go to the same PSP account. The
     * account stored with the payment wins over the merchant's current contract (a corrected or migrated account ref
     * would make a lookup answer NotFound for an operation that exists on the old account); the current contract is
     * only a fallback for payments stored before the account was recorded.
     */
    PspContract contractOf(PaymentTransaction payment) {
        if (payment.pspMerchantAccountRef() != null) {
            return new PspContract(payment.merchantId(), payment.pspCode(), payment.pspMerchantAccountRef());
        }
        return contracts.findContract(payment.merchantId(), payment.pspCode())
                .orElseThrow(() -> new NoPspContractException(payment.merchantId()));
    }

    /**
     * Derived from our own ids only, so every attempt of the same follow-up (first call, client retry, reconciliation)
     * carries the same key and the PSP returns the first result instead of executing it again.
     */
    static String pspIdempotencyKey(PaymentId paymentId, PendingOperation pending) {
        return switch (pending.type()) {
            case CAPTURE -> paymentId + ":capture:" + pending.amount().amountMinor();
            case VOID -> paymentId + ":void";
            case REFUND -> paymentId + ":refund:" + pending.idempotencyKey().value();
            case AUTHORIZATION -> throw new IllegalStateException("An authorization is never pending");
        };
    }
}
