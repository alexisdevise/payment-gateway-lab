package com.alexis.payment.application;

import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PendingOperation;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;

import java.time.Clock;

/**
 * How a final PSP outcome changes an unresolved payment, whoever learned it: the synchronous answer, a client retry or
 * a reconciliation replay / lookup ({@link PspCalls}), or a PSP webhook ({@link PspEventService}). One place, so that
 * every path goes through exactly the same transitions of {@link PaymentTransaction}. Never saves.
 */
final class PspOutcomes {

    private final Clock clock;

    PspOutcomes(Clock clock) {
        this.clock = clock;
    }

    /** Outcome of the authorization of an INITIATED payment. Unavailable: the payment stays INITIATED. */
    void applyAuthorization(PaymentTransaction payment, PspResponse response) {
        switch (response) {
            case PspResponse.Approved approved -> payment.markAuthorized(approved.reference(), clock.instant());
            case PspResponse.Declined declined -> payment.markAuthorizationDeclined(declined.reasonCode(), clock.instant());
            case PspResponse.Unavailable ignored -> {
                // Outcome unknown: the payment stays INITIATED.
            }
        }
    }

    /** Outcome of the claimed capture / void / refund {@code pending}. Unavailable: the claim stays. */
    void applyPending(PaymentTransaction payment, PendingOperation pending, PspResponse response) {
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
}
