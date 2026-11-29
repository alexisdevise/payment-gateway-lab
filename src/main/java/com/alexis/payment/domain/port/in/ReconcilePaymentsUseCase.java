package com.alexis.payment.domain.port.in;

import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Background job: resolves payments whose PSP outcome stayed unknown because the client never retried (INITIATED
 * authorization, or a capture / void / refund still claimed): replays the PSP call, or asks the PSP for its status
 * once the call is too old to be replayed. See docs/adr/0004.
 */
public interface ReconcilePaymentsUseCase {

    /**
     * One run: at most {@code batchSize} payments replayed and {@code batchSize} looked up, oldest first, payments
     * deferred after a fruitless lookup left out until their backoff ends.
     */
    ReconciliationReport reconcile(ReconcileCommand command);

    /**
     * @param minAge              a payment is only replayed once untouched for this long (lets in-flight requests
     *                            finish)
     * @param maxAge              no replay once the first PSP attempt is older than this: it must stay below the PSP's
     *                            idempotency-key retention, past which a replay could execute the operation a second
     *                            time; older payments get a PSP status lookup instead
     * @param batchSize           maximum number of payments replayed (and of older payments looked up) per run
     * @param retryBackoff        a status lookup that gave nothing (PSP unavailable, error) is not asked again before
     *                            this delay, so that the same payments do not fill every batch
     * @param manualReviewBackoff same for a payment left to a human (PSP without lookup): reported again after this
     *                            delay
     */
    record ReconcileCommand(Duration minAge, Duration maxAge, int batchSize, Duration retryBackoff,
                            Duration manualReviewBackoff) {
        public ReconcileCommand {
            Objects.requireNonNull(minAge, "minAge");
            Objects.requireNonNull(maxAge, "maxAge");
            Objects.requireNonNull(retryBackoff, "retryBackoff");
            Objects.requireNonNull(manualReviewBackoff, "manualReviewBackoff");
            if (minAge.isNegative() || maxAge.compareTo(minAge) <= 0) {
                throw new IllegalArgumentException("Expected 0 <= minAge < maxAge");
            }
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize must be > 0");
            }
            if (!retryBackoff.isPositive() || !manualReviewBackoff.isPositive()) {
                throw new IllegalArgumentException("Lookup backoffs must be > 0");
            }
        }
    }

    enum Resolution {
        /** PSP approved (on replay or status lookup): the authorization / follow-up is completed and saved. */
        APPROVED,
        /** PSP declined: FAILED authorization, or follow-up journaled as declined and released. */
        DECLINED,
        /**
         * PSP (or its status lookup) still unavailable: payment unchanged, retried by a later run (a lookup only
         * after {@link ReconcileCommand#retryBackoff()}).
         */
        UNAVAILABLE,
        /** Someone else (client retry, another replica) changed the payment meanwhile: skipped. */
        CONCURRENT_UPDATE,
        /**
         * Too old to be replayed (see {@link ReconcileCommand#maxAge()}) and the PSP confirmed it never processed the
         * first attempt: authorization FAILED ({@code reconciliation_timeout}), or follow-up journaled as failed and
         * released.
         */
        EXPIRED,
        /**
         * Too old to be replayed and the PSP offers no status lookup: left as is for a human, reported again after
         * {@link ReconcileCommand#manualReviewBackoff()}.
         */
        MANUAL_REVIEW,
        /** Unexpected error on this payment (no contract, bug...): skipped, the rest of the batch goes on. */
        ERROR
    }

    /** @param error simple class name of the exception for {@link Resolution#ERROR}, null otherwise (no message: no data) */
    record Outcome(PaymentId paymentId, OperationType operation, Resolution resolution, String error) {
    }

    /**
     * @param stalePayments unresolved payments past {@code maxAge} at the end of the run, deferred ones included: the
     *                      whole backlog left to lookups or to a human, not capped by {@code batchSize}
     */
    record ReconciliationReport(List<Outcome> outcomes, long stalePayments) {
        public ReconciliationReport {
            outcomes = List.copyOf(outcomes);
        }

        public long count(Resolution resolution) {
            return outcomes.stream().filter(o -> o.resolution() == resolution).count();
        }
    }
}
