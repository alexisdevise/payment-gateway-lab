package com.alexis.payment.domain.port.in;

import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Background job: resolves payments whose PSP outcome stayed unknown because the client never retried (INITIATED
 * authorization, or a capture / void / refund still claimed). See docs/adr/0004.
 */
public interface ReconcilePaymentsUseCase {

    /** One run: at most {@code batchSize} payments replayed, oldest {@code updated_at} first. */
    ReconciliationReport reconcile(ReconcileCommand command);

    /**
     * @param minAge    a payment is only replayed once untouched for this long (lets in-flight requests finish)
     * @param maxAge    no replay once the first PSP attempt is older than this: it must stay below the PSP's
     *                  idempotency-key retention, past which a replay could execute the operation a second time
     * @param batchSize maximum number of payments replayed (and of payments reported for manual review) per run
     */
    record ReconcileCommand(Duration minAge, Duration maxAge, int batchSize) {
        public ReconcileCommand {
            Objects.requireNonNull(minAge, "minAge");
            Objects.requireNonNull(maxAge, "maxAge");
            if (minAge.isNegative() || maxAge.compareTo(minAge) <= 0) {
                throw new IllegalArgumentException("Expected 0 <= minAge < maxAge");
            }
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize must be > 0");
            }
        }
    }

    enum Resolution {
        /** PSP approved: the authorization / follow-up is completed and saved. */
        APPROVED,
        /** PSP declined: FAILED authorization, or follow-up journaled as declined and released. */
        DECLINED,
        /** PSP still unavailable: nothing written, retried by a later run. */
        UNAVAILABLE,
        /** Someone else (client retry, another replica) changed the payment meanwhile: skipped. */
        CONCURRENT_UPDATE,
        /** Too old to be replayed safely (see {@link ReconcileCommand#maxAge()}): left as is for a human. */
        MANUAL_REVIEW,
        /** Unexpected error on this payment (no contract, bug...): skipped, the rest of the batch goes on. */
        ERROR
    }

    /** @param error simple class name of the exception for {@link Resolution#ERROR}, null otherwise (no message: no data) */
    record Outcome(PaymentId paymentId, OperationType operation, Resolution resolution, String error) {
    }

    record ReconciliationReport(List<Outcome> outcomes) {
        public ReconciliationReport {
            outcomes = List.copyOf(outcomes);
        }

        public long count(Resolution resolution) {
            return outcomes.stream().filter(o -> o.resolution() == resolution).count();
        }
    }
}
