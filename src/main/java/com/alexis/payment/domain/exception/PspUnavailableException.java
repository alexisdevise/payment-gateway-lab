package com.alexis.payment.domain.exception;

import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;

import java.time.Duration;

/**
 * The PSP outcome is unknown (timeout, 5xx), or the PSP was not called because it is known to be down (circuit open,
 * too many calls in flight). The payment keeps its current state and the client must retry with the same
 * Idempotency-Key: the retry reuses the same PSP idempotency key, so the PSP never charges twice.
 */
public class PspUnavailableException extends DomainException {

    private final Duration retryAfter;

    public PspUnavailableException(PaymentId id, OperationType operation) {
        this(id, operation, null);
    }

    /** @param retryAfter how long a retry is pointless, when known (circuit open); {@code null} otherwise */
    public PspUnavailableException(PaymentId id, OperationType operation, Duration retryAfter) {
        super("psp_unavailable", operation + " outcome unknown for payment " + id + ", retry with the same Idempotency-Key");
        this.retryAfter = retryAfter;
    }

    /** {@code null} when unknown. */
    public Duration retryAfter() {
        return retryAfter;
    }
}
