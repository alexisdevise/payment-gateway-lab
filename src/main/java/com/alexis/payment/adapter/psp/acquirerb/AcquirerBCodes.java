package com.alexis.payment.adapter.psp.acquirerb;

import java.util.Map;

/**
 * What the outbound connector (adapter.out.psp.acquirerb) and the inbound webhook endpoint
 * (adapter.in.web.webhook.acquirerb) of the fictional acquirer {@value #PSP_CODE} must agree on, kept in one place:
 * an inbound adapter may not depend on an outbound one (HexagonalArchitectureTest).
 */
public final class AcquirerBCodes {

    public static final String PSP_CODE = "acquirer_b";

    /** Failure code of a refusal without code, or with a code not in {@link #REFUSALS}. */
    public static final String UNSPECIFIED_REFUSAL = "psp_refused";

    /** Bounded set of failure codes stored as failure_code: the acquirer's numeric codes never reach the DB as is. */
    public static final Map<Integer, String> REFUSALS = Map.of(
            100, "card_declined",
            101, "insufficient_funds",
            102, "expired_card",
            103, "suspected_fraud",
            104, "invalid_payment_method",
            200, "authorization_expired",
            201, "amount_exceeds_authorization",
            202, "amount_exceeds_captured");

    private AcquirerBCodes() {
    }
}
