package com.alexis.payment.domain.model;

import com.alexis.payment.domain.exception.AmountExceededException;
import com.alexis.payment.domain.exception.IdempotencyConflictException;
import com.alexis.payment.domain.exception.InvalidStateTransitionException;
import com.alexis.payment.domain.exception.OperationInProgressException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Aggregate root. Every state transition goes through this class; nothing else mutates a payment.
 *
 * <p>Follow-ups (capture, void, refund) are two-phase: {@code beginXxx()} validates the request against the state
 * machine and claims a {@link PendingOperation}, which is saved <b>before</b> the PSP call; the PSP result then
 * completes it ({@link #capture}, {@link #voidAuthorization}, {@link #refund} or {@link #recordDeclinedOperation}).
 * Each PSP outcome is journaled as a {@link PaymentOperation}, collected by the repository.
 */
public final class PaymentTransaction {

    /** Failure code of an operation the PSP confirmed it never processed, given up by reconciliation. */
    public static final String RECONCILIATION_TIMEOUT = "reconciliation_timeout";

    private final PaymentId id;
    private final MerchantId merchantId;
    private final IdempotencyKey idempotencyKey;
    private final String requestFingerprint;
    private final Money amount;
    private final String pspCode;
    /**
     * PSP account the authorization was sent on: every follow-up and status lookup must go to that same account,
     * whatever the merchant's contract says today. Null only for payments stored before it was recorded.
     */
    private final String pspMerchantAccountRef;
    private final PspToken pspToken;
    private final EncryptedPayload encryptedPayload;
    private final Instant createdAt;
    /** Opaque persistence token for optimistic locking (the PSP call happens between load and save). */
    private final long version;

    private PaymentStatus status;
    private Money capturedAmount;
    private Money refundedAmount;
    private PspReference pspReference;
    private String failureCode;
    private PendingOperation pendingOperation;
    private Instant updatedAt;

    private final List<PaymentOperation> unsavedOperations = new ArrayList<>();

    private PaymentTransaction(PaymentId id, MerchantId merchantId, IdempotencyKey idempotencyKey,
                               String requestFingerprint, Money amount, String pspCode,
                               String pspMerchantAccountRef, PspToken pspToken,
                               EncryptedPayload encryptedPayload, PaymentStatus status, Money capturedAmount,
                               Money refundedAmount, PspReference pspReference, String failureCode,
                               PendingOperation pendingOperation, Instant createdAt, Instant updatedAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.merchantId = Objects.requireNonNull(merchantId, "merchantId");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        this.requestFingerprint = Objects.requireNonNull(requestFingerprint, "requestFingerprint");
        this.amount = Objects.requireNonNull(amount, "amount");
        this.pspCode = Objects.requireNonNull(pspCode, "pspCode");
        this.pspMerchantAccountRef = pspMerchantAccountRef;
        this.pspToken = Objects.requireNonNull(pspToken, "pspToken");
        this.encryptedPayload = Objects.requireNonNull(encryptedPayload, "encryptedPayload");
        this.status = Objects.requireNonNull(status, "status");
        this.capturedAmount = Objects.requireNonNull(capturedAmount, "capturedAmount");
        this.refundedAmount = Objects.requireNonNull(refundedAmount, "refundedAmount");
        this.pspReference = pspReference;
        this.failureCode = failureCode;
        this.pendingOperation = pendingOperation;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
        this.version = version;
    }

    public static PaymentTransaction initiate(PaymentId id, MerchantId merchantId, IdempotencyKey idempotencyKey,
                                              String requestFingerprint, Money amount, String pspCode,
                                              String pspMerchantAccountRef, PspToken pspToken,
                                              EncryptedPayload encryptedPayload, Instant now) {
        if (amount.isZero()) {
            throw new IllegalArgumentException("amountMinor must be > 0");
        }
        Objects.requireNonNull(pspMerchantAccountRef, "pspMerchantAccountRef");
        Money zero = Money.zero(amount.currency());
        return new PaymentTransaction(id, merchantId, idempotencyKey, requestFingerprint, amount, pspCode,
                pspMerchantAccountRef, pspToken, encryptedPayload, PaymentStatus.INITIATED, zero, zero, null, null, null,
                now, now, 0L);
    }

    /** Rebuilds an aggregate from storage. No invariant re-check beyond nullity: storage is trusted (DB constraints). */
    public static PaymentTransaction rehydrate(PaymentId id, MerchantId merchantId, IdempotencyKey idempotencyKey,
                                               String requestFingerprint, Money amount, String pspCode,
                                               String pspMerchantAccountRef, PspToken pspToken,
                                               EncryptedPayload encryptedPayload,
                                               PaymentStatus status, Money capturedAmount, Money refundedAmount,
                                               PspReference pspReference, String failureCode,
                                               PendingOperation pendingOperation, Instant createdAt,
                                               Instant updatedAt, long version) {
        return new PaymentTransaction(id, merchantId, idempotencyKey, requestFingerprint, amount, pspCode,
                pspMerchantAccountRef, pspToken, encryptedPayload, status, capturedAmount, refundedAmount, pspReference,
                failureCode, pendingOperation, createdAt, updatedAt, version);
    }

    // ---------------------------------------------------------------- authorization

    public void markAuthorized(PspReference reference, Instant now) {
        transitionTo(PaymentStatus.AUTHORIZED, now);
        this.pspReference = Objects.requireNonNull(reference, "reference");
        journal(OperationType.AUTHORIZATION, amount, true, reference, null, null, now);
    }

    public void markAuthorizationDeclined(String reasonCode, Instant now) {
        transitionTo(PaymentStatus.FAILED, now);
        this.failureCode = reasonCode;
        journal(OperationType.AUTHORIZATION, amount, false, null, null, reasonCode, now);
    }

    /**
     * Reconciliation: the PSP confirmed it never processed the authorization (no money held on the card), and it is
     * too old to be sent again. The payment fails with {@link #RECONCILIATION_TIMEOUT}.
     */
    public void expireAuthorization(Instant now) {
        markAuthorizationDeclined(RECONCILIATION_TIMEOUT, now);
    }

    /**
     * Reconciliation: the PSP confirmed it never processed the pending capture / void / refund, and it is too old to
     * be sent again. The claim is released and the attempt journaled as failed; the payment state is unchanged, so
     * the merchant may send a new follow-up.
     */
    public void abandonPendingOperation(Instant now) {
        if (pendingOperation == null) {
            throw new IllegalStateException("No pending operation on payment " + id);
        }
        PendingOperation abandoned = pendingOperation;
        recordDeclinedOperation(abandoned.type(), abandoned.amount(), RECONCILIATION_TIMEOUT,
                abandoned.idempotencyKey(), now);
    }

    // ---------------------------------------------------------------- capture

    public void assertCapturable(Money requested) {
        requireTransition(PaymentStatus.CAPTURED);
        requirePositive(requested);
        if (requested.isGreaterThan(amount)) {
            throw new AmountExceededException("Capture", requested, amount);
        }
    }

    /** Claims the capture before calling the PSP; resumes it if the very same capture is already pending. */
    public void beginCapture(Money requested, Instant now) {
        begin(OperationType.CAPTURE, requested, null, now, () -> assertCapturable(requested));
    }

    public void capture(Money requested, PspReference captureReference, Instant now) {
        completePending(OperationType.CAPTURE, requested, null);
        assertCapturable(requested);
        transitionTo(PaymentStatus.CAPTURED, now);
        this.capturedAmount = requested;
        journal(OperationType.CAPTURE, requested, true, captureReference, null, null, now);
    }

    // ---------------------------------------------------------------- void

    public void assertVoidable() {
        requireTransition(PaymentStatus.VOIDED);
    }

    public void beginVoid(Instant now) {
        begin(OperationType.VOID, amount, null, now, this::assertVoidable);
    }

    public void voidAuthorization(PspReference voidReference, Instant now) {
        completePending(OperationType.VOID, amount, null);
        transitionTo(PaymentStatus.VOIDED, now);
        journal(OperationType.VOID, amount, true, voidReference, null, null, now);
    }

    // ---------------------------------------------------------------- refund

    public void assertRefundable(Money requested) {
        if (status != PaymentStatus.CAPTURED) {
            throw new InvalidStateTransitionException(status, PaymentStatus.REFUNDED);
        }
        requirePositive(requested);
        Money remaining = remainingRefundable();
        if (requested.isGreaterThan(remaining)) {
            throw new AmountExceededException("Refund", requested, remaining);
        }
    }

    public void beginRefund(Money requested, IdempotencyKey operationKey, Instant now) {
        Objects.requireNonNull(operationKey, "operationKey");
        begin(OperationType.REFUND, requested, operationKey, now, () -> assertRefundable(requested));
    }

    public void refund(Money requested, PspReference refundReference, IdempotencyKey operationKey, Instant now) {
        completePending(OperationType.REFUND, requested, operationKey);
        assertRefundable(requested);
        this.refundedAmount = refundedAmount.plus(requested);
        if (refundedAmount.equals(capturedAmount)) {
            transitionTo(PaymentStatus.REFUNDED, now);
        } else {
            this.updatedAt = now;
        }
        journal(OperationType.REFUND, requested, true, refundReference, operationKey, null, now);
    }

    public Money remainingRefundable() {
        return capturedAmount.minus(refundedAmount);
    }

    // ---------------------------------------------------------------- declined follow-ups

    /** PSP refused a capture/void/refund: state unchanged, but the attempt is journaled for audit. */
    public void recordDeclinedOperation(OperationType type, Money requested, String reasonCode,
                                        IdempotencyKey operationKey, Instant now) {
        if (type == OperationType.AUTHORIZATION) {
            throw new IllegalArgumentException("Use markAuthorizationDeclined for authorizations");
        }
        completePending(type, requested, operationKey);
        this.updatedAt = now;
        journal(type, requested, false, null, operationKey, reasonCode, now);
    }

    /** Returns and clears the operations produced since load, for the repository to append. */
    public List<PaymentOperation> pullNewOperations() {
        List<PaymentOperation> copy = List.copyOf(unsavedOperations);
        unsavedOperations.clear();
        return copy;
    }

    // ---------------------------------------------------------------- internals

    private void begin(OperationType type, Money requested, IdempotencyKey operationKey, Instant now,
                       Runnable stateCheck) {
        if (pendingOperation != null) {
            if (operationKey != null && operationKey.equals(pendingOperation.idempotencyKey())
                    && !pendingOperation.isSameRequest(type, requested, operationKey)) {
                // Same answer as once the refund is journaled: the key is bound to its first amount.
                throw new IdempotencyConflictException(operationKey.value());
            }
            if (!pendingOperation.isSameRequest(type, requested, operationKey)) {
                throw new OperationInProgressException(id, pendingOperation.type());
            }
            // Retry of an attempt whose PSP outcome is unknown: same request, same PSP idempotency key.
            this.updatedAt = now;
            return;
        }
        stateCheck.run();
        this.pendingOperation = new PendingOperation(type, requested, operationKey, now);
        this.updatedAt = now;
    }

    private void completePending(OperationType type, Money requested, IdempotencyKey operationKey) {
        if (pendingOperation == null || !pendingOperation.isSameRequest(type, requested, operationKey)) {
            throw new IllegalStateException("No pending " + type + " matching this result on payment " + id);
        }
        this.pendingOperation = null;
    }

    private void transitionTo(PaymentStatus target, Instant now) {
        requireTransition(target);
        this.status = target;
        this.updatedAt = now;
    }

    private void requireTransition(PaymentStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new InvalidStateTransitionException(status, target);
        }
    }

    private void requirePositive(Money requested) {
        amount.requireSameCurrency(requested);
        if (requested.isZero()) {
            throw new IllegalArgumentException("amountMinor must be > 0");
        }
    }

    private void journal(OperationType type, Money opAmount, boolean succeeded, PspReference ref,
                         IdempotencyKey opKey, String failure, Instant now) {
        unsavedOperations.add(new PaymentOperation(type, opAmount, succeeded, ref, opKey, failure, now));
    }

    // ---------------------------------------------------------------- accessors

    public PaymentId id() { return id; }
    public MerchantId merchantId() { return merchantId; }
    public IdempotencyKey idempotencyKey() { return idempotencyKey; }
    public String requestFingerprint() { return requestFingerprint; }
    public Money amount() { return amount; }
    public String pspCode() { return pspCode; }
    /** Null for payments stored before the account was recorded (V3): use the merchant's contract then. */
    public String pspMerchantAccountRef() { return pspMerchantAccountRef; }
    public PspToken pspToken() { return pspToken; }
    public EncryptedPayload encryptedPayload() { return encryptedPayload; }
    public PaymentStatus status() { return status; }
    public Money capturedAmount() { return capturedAmount; }
    public Money refundedAmount() { return refundedAmount; }
    public PspReference pspReference() { return pspReference; }
    public String failureCode() { return failureCode; }
    public PendingOperation pendingOperation() { return pendingOperation; }
    public Instant createdAt() { return createdAt; }
    public Instant updatedAt() { return updatedAt; }
    public long version() { return version; }

    @Override
    public String toString() {
        // Deliberately no payload / token content: this object may end up in logs.
        return "PaymentTransaction[id=" + id + ", merchant=" + merchantId + ", status=" + status + ", amount=" + amount + "]";
    }
}
