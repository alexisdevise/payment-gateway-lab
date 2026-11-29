package com.alexis.payment.domain.port.out;

import com.alexis.payment.domain.model.EncryptedPayload;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;

import java.time.Duration;

/**
 * Outbound port to external PSPs. Implementations translate to each PSP contract and are the only place where the
 * {@link EncryptedPayload} is decrypted (in memory, never logged).
 *
 * <p>Every call carries a {@code pspIdempotencyKey} derived from our own ids, so a retry after an unknown outcome
 * can never produce a second charge/capture/refund at the PSP.
 */
public interface PspAdapterPort {

    PspResponse authorize(AuthorizationRequest request);

    PspResponse capture(PspContract contract, PspReference authorization, Money amount, String pspIdempotencyKey);

    PspResponse voidAuthorization(PspContract contract, PspReference authorization, String pspIdempotencyKey);

    PspResponse refund(PspContract contract, PspReference authorization, Money amount, String pspIdempotencyKey);

    /**
     * Asks the PSP what it did with the request sent under {@code pspIdempotencyKey}, without sending it again. Used
     * for payments too old to be replayed safely (past the PSP's idempotency-key retention a replay could execute the
     * operation a second time). Implementations must look the operation up in a record the PSP keeps for good (for
     * instance its own payment search by merchant reference, set to the same key), not in the idempotency cache, and
     * may answer {@link PspLookup.NotFound} only when the PSP states that no such operation exists.
     *
     * <p>{@code contract} must carry the PSP account the operation was sent on (the account stored with the payment,
     * not the merchant's current contract): NotFound is scoped to that account, and an answer about another account
     * would expire a real authorization or release a refund already paid back. PSP states such as "received",
     * "pending" or "processing" mean the PSP knows the operation but has no final outcome yet: they map to
     * {@link PspLookup.Unavailable}, never to NotFound.
     */
    PspLookup lookup(PspContract contract, String pspIdempotencyKey);

    /**
     * merchantId + idempotencyKey are the AES-GCM associated data the consumer bound the ciphertext to:
     * a payload copied into another payment fails to decrypt.
     */
    record AuthorizationRequest(PspContract contract, PaymentId paymentId, MerchantId merchantId,
                                IdempotencyKey idempotencyKey, Money amount, PspToken pspToken,
                                EncryptedPayload encryptedPayload) {
        public String pspIdempotencyKey() {
            return pspIdempotencyKey(paymentId);
        }

        public static String pspIdempotencyKey(PaymentId paymentId) {
            return paymentId + ":authorize";
        }
    }

    /** Closed set of outcomes: the compiler forces every caller to handle all three. */
    sealed interface PspResponse {
        record Approved(PspReference reference) implements PspResponse {
        }

        /** The PSP answered and refused (card declined, invalid payload...). Final outcome. */
        record Declined(String reasonCode) implements PspResponse {
        }

        /**
         * Outcome unknown, safe to retry with the same PSP idempotency key: timeout / 5xx / network, but also a
         * request the PSP rejected (3xx / 4xx), an unreadable answer or a status without final outcome (pending).
         * Also returned WITHOUT calling the PSP when the PSP is known to be down (circuit open, too many calls in
         * flight): nothing was sent, so the retry is just as safe.
         *
         * @param retryAfter when known, how long a retry is pointless (circuit still open); {@code null} otherwise
         * @param pspFault   {@code true} only when the PSP itself is down or overloaded (5xx, 429, timeout, transport
         *                   error): the only kind of answer a circuit breaker may count against the PSP. {@code false}
         *                   for anything a single caller can provoke with its own requests (rejected request, bad or
         *                   pending answer, connector-side error): such answers must never cut the PSP off for every
         *                   merchant. The one-argument constructor sets {@code false}: an unclassified answer never
         *                   opens a circuit, a connector states a PSP fault explicitly ({@link #pspFault(String)})
         */
        record Unavailable(String reason, Duration retryAfter, boolean pspFault) implements PspResponse {
            public Unavailable {
                if (retryAfter != null && retryAfter.isNegative()) {
                    throw new IllegalArgumentException("retryAfter must be >= 0");
                }
            }

            /** Not a PSP fault (see {@link #pspFault()}). */
            public Unavailable(String reason) {
                this(reason, null, false);
            }

            /** The PSP is down or overloaded: counted by the circuit breaker. */
            public static Unavailable pspFault(String reason) {
                return new Unavailable(reason, null, true);
            }
        }
    }

    /** Answer of {@link #lookup}: closed set, like {@link PspResponse}. */
    sealed interface PspLookup {
        /** The PSP processed the request: {@code outcome} is the final answer it gave (Approved or Declined). */
        record Found(PspResponse outcome) implements PspLookup {
            public Found {
                if (!(outcome instanceof PspResponse.Approved) && !(outcome instanceof PspResponse.Declined)) {
                    throw new IllegalArgumentException("A found operation has a final outcome");
                }
            }
        }

        /**
         * The PSP states it never received this request on the account it was sent on: safe to give it up. Never for
         * a request it knows but has not finished (received / pending: {@link Unavailable}).
         */
        record NotFound() implements PspLookup {
        }

        /**
         * Timeout / 5xx / network, or a PSP state without a final outcome yet: nothing learned, ask again later.
         * {@code pspFault}: same meaning as {@link PspResponse.Unavailable#pspFault()}, {@code false} by default.
         */
        record Unavailable(String reason, boolean pspFault) implements PspLookup {
            public Unavailable(String reason) {
                this(reason, false);
            }
        }

        /** This PSP has no lookup endpoint: a human must check its back office. */
        record Unsupported() implements PspLookup {
        }
    }
}
