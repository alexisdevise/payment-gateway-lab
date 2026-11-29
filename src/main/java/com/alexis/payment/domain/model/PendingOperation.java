package com.alexis.payment.domain.model;

import java.time.Instant;
import java.util.Objects;

/**
 * A capture, void or refund claimed on the payment before its PSP call and not yet resolved.
 *
 * <p>Claiming it bumps the payment version, so at most one follow-up reaches the PSP at a time, and a crash between
 * the PSP answer and the final save leaves this row as evidence for reconciliation. A retry of the very same request
 * resumes it with the same PSP idempotency key; any other follow-up is refused until it is resolved.
 *
 * @param idempotencyKey client key of a refund; null for capture and void
 */
public record PendingOperation(OperationType type, Money amount, IdempotencyKey idempotencyKey, Instant startedAt) {

    public PendingOperation {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(startedAt, "startedAt");
        if (type == OperationType.AUTHORIZATION) {
            throw new IllegalArgumentException("An authorization is tracked by the INITIATED status, not as pending");
        }
    }

    public boolean isSameRequest(OperationType otherType, Money otherAmount, IdempotencyKey otherKey) {
        return type == otherType && amount.equals(otherAmount) && Objects.equals(idempotencyKey, otherKey);
    }
}
