package com.alexis.payment.domain.port.in;

import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;

import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Inbound PSP webhooks (docs/adr/0008): the final outcome of an operation, pushed by the PSP, applied to the payment
 * it belongs to through the same transitions as a synchronous answer, a client retry or a reconciliation replay.
 *
 * <p>The caller (the webhook endpoint) has already authenticated the PSP (signature) and mapped its wire format to a
 * {@link PspEvent}. This use case decides, from our own records only, whether the event is the outcome of what is
 * pending on the payment, and records every event it processed once, so that a redelivery is never applied twice.
 */
public interface HandlePspEventUseCase {

    /**
     * @throws com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException the payment kept changing under the
     *         event (client retry, reconciliation) even after one retry: nothing recorded, the PSP must redeliver
     */
    Result handle(PspEvent event);

    /**
     * A PSP outcome in connector-neutral form. Every field is PSP-controlled input: validated here, whatever the
     * connector already checked.
     *
     * @param pspCode            PSP that signed the event (from the authenticated endpoint, never from the body)
     * @param eventId            PSP id of the event: the de-duplication key, with {@code pspCode}
     * @param operation          operation the outcome is about
     * @param merchantAccountRef PSP account the operation was executed on
     * @param pspIdempotencyKey  OUR PSP idempotency key of the operation, echoed by the PSP (see
     *                           {@code PspAdapterPort}): {@code <paymentId>:authorize}, {@code <paymentId>:capture:<minor>},
     *                           {@code <paymentId>:void}, {@code <paymentId>:refund:<idempotencyKey>}
     * @param amount             amount of the operation (the authorized amount for an authorization or a void)
     * @param outcome            {@link PspResponse.Approved} (with the PSP reference of the operation) or
     *                           {@link PspResponse.Declined} (bounded failure code); never Unavailable
     * @param occurredAt         when the PSP produced the outcome (informational: ordering is never trusted)
     */
    record PspEvent(String pspCode, String eventId, OperationType operation, String merchantAccountRef,
                    String pspIdempotencyKey, Money amount, PspResponse outcome, Instant occurredAt) {

        private static final Pattern PSP_CODE = Pattern.compile("[A-Za-z0-9_]{1,32}");
        /** Same allow-list as a PspReference: stored, logged. */
        private static final Pattern EVENT_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
        private static final Pattern ACCOUNT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
        /** {@code <36-char payment id>:refund:<128-char client key>} is the longest key we build. */
        private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{1,200}");
        private static final Pattern FAILURE_CODE = Pattern.compile("[a-z0-9_]{1,64}");

        public PspEvent {
            requireMatch(pspCode, PSP_CODE, "pspCode");
            requireMatch(eventId, EVENT_ID, "eventId");
            Objects.requireNonNull(operation, "operation");
            requireMatch(merchantAccountRef, ACCOUNT, "merchantAccountRef");
            requireMatch(pspIdempotencyKey, KEY, "pspIdempotencyKey");
            Objects.requireNonNull(amount, "amount");
            if (amount.isZero()) {
                throw new IllegalArgumentException("amount must be > 0");
            }
            switch (Objects.requireNonNull(outcome, "outcome")) {
                case PspResponse.Approved approved -> Objects.requireNonNull(approved.reference(), "reference");
                case PspResponse.Declined declined -> requireMatch(declined.reasonCode(), FAILURE_CODE, "reasonCode");
                case PspResponse.Unavailable ignored ->
                        throw new IllegalArgumentException("A PSP event carries a final outcome");
            }
            Objects.requireNonNull(occurredAt, "occurredAt");
        }

        public boolean approved() {
            return outcome instanceof PspResponse.Approved;
        }

        /** Messages name the field, never the rejected value. */
        private static void requireMatch(String value, Pattern pattern, String field) {
            if (value == null || !pattern.matcher(value).matches()) {
                throw new IllegalArgumentException(field + " must match " + pattern.pattern());
            }
        }
    }

    enum Outcome {
        /** Outcome of what was pending: applied to the payment and saved with the event record, atomically. */
        APPLIED,
        /** Nothing to apply (already resolved the same way, not ours, mismatch...): recorded, payment unchanged. */
        IGNORED,
        /**
         * Contradicts what we recorded (e.g. approved by the PSP, FAILED or released here): recorded, payment
         * unchanged, never overwritten. Needs a human: alert.
         */
        CONFLICT,
        /** Event id already processed: nothing done again. */
        DUPLICATE
    }

    /**
     * @param reason    bounded code ({@link Reason}), null for APPLIED and DUPLICATE
     * @param paymentId the payment the event was matched to, null when none was found (or for DUPLICATE)
     */
    record Result(Outcome outcome, String reason, PaymentId paymentId) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
        }
    }

    /** Reason codes of IGNORED / CONFLICT events: a closed set (stored, logged, never PSP text). */
    final class Reason {
        /** The key does not start with one of our payment ids. */
        public static final String UNKNOWN_REFERENCE = "unknown_reference";
        /** No payment with that id. */
        public static final String UNKNOWN_PAYMENT = "unknown_payment";
        /** The payment was sent to another PSP. */
        public static final String PSP_MISMATCH = "psp_mismatch";
        /** The event comes from another PSP account than the one the payment was sent on. */
        public static final String ACCOUNT_MISMATCH = "account_mismatch";
        /** The key is not the one we build for this operation (type, amount or refund key). */
        public static final String REFERENCE_MISMATCH = "reference_mismatch";
        /** Amount or currency differs from the operation's. */
        public static final String AMOUNT_MISMATCH = "amount_mismatch";
        /** The operation was already resolved with this same outcome (synchronous answer, retry, reconciliation). */
        public static final String ALREADY_RESOLVED = "already_resolved";
        /** A decline for an operation that is not pending and was never recorded as approved: nothing to change. */
        public static final String NOT_PENDING = "not_pending";
        /** CONFLICT: the PSP's outcome contradicts the one recorded here. */
        public static final String OUTCOME_MISMATCH = "outcome_mismatch";
        /** CONFLICT: approved by the PSP, never recorded here as approved nor pending. */
        public static final String APPROVED_NOT_RECORDED = "approved_not_recorded";

        private Reason() {
        }
    }
}
