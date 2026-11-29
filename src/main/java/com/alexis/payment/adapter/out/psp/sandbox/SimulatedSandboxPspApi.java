package com.alexis.payment.adapter.out.psp.sandbox;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-process simulation of a PSP, good enough to exercise every branch end to end:
 * <ul>
 *   <li>token {@code tok_sandbox_decline} -> refused</li>
 *   <li>token {@code tok_sandbox_unavailable} -> technical error (outcome unknown)</li>
 *   <li>anything else -> approved</li>
 * </ul>
 * Like a real PSP it de-duplicates on the idempotency key within a merchant account: the same account + key always
 * returns the first result, and an account never sees another account's operations.
 * {@link #loseResponses(boolean)} simulates a timeout AFTER the PSP processed the call (outcome unknown to us).
 * {@link #findOperation} answers from the same records, kept forever (a real PSP keeps its payments, not its
 * idempotency cache).
 */
public class SimulatedSandboxPspApi implements SandboxPspApi {

    public static final String DECLINE_TOKEN = "tok_sandbox_decline";
    public static final String UNAVAILABLE_TOKEN = "tok_sandbox_unavailable";

    /** Keyed by {@link #operationKey}: merchant account + idempotency key. */
    private final Map<String, SandboxResult> responsesByOperation = new ConcurrentHashMap<>();
    private final Map<String, Long> refundedMinorByAuthorization = new ConcurrentHashMap<>();
    private volatile boolean losingResponses;

    @Override
    public SandboxResult authorize(AuthorizeCall call) {
        if (UNAVAILABLE_TOKEN.equals(call.paymentMethodToken())) {
            // Not memoized: outcome unknown. Not flagged pspDown: one merchant's token must not open the circuit
            // for everyone (loseResponses, a PSP-wide failure, is flagged).
            return new SandboxResult("error", null, "upstream_timeout");
        }
        String operation = operationKey(call.merchantAccount(), call.idempotencyKey());
        return answer(responsesByOperation.computeIfAbsent(operation, k ->
                DECLINE_TOKEN.equals(call.paymentMethodToken())
                        ? new SandboxResult("refused", null, "card_declined")
                        : approved("auth")));
    }

    @Override
    public SandboxResult capture(String merchantAccount, String authorizationId, long amountMinor, String currency,
                                 String idempotencyKey) {
        return answer(responsesByOperation.computeIfAbsent(operationKey(merchantAccount, idempotencyKey),
                k -> approved("cap")));
    }

    @Override
    public SandboxResult cancel(String merchantAccount, String authorizationId, String idempotencyKey) {
        return answer(responsesByOperation.computeIfAbsent(operationKey(merchantAccount, idempotencyKey),
                k -> approved("cnl")));
    }

    @Override
    public SandboxResult refund(String merchantAccount, String authorizationId, long amountMinor, String currency,
                                String idempotencyKey) {
        return answer(responsesByOperation.computeIfAbsent(operationKey(merchantAccount, idempotencyKey), k -> {
            refundedMinorByAuthorization.merge(authorizationId, amountMinor, Long::sum);
            return approved("ref");
        }));
    }

    @Override
    public SandboxResult findOperation(String merchantAccount, String idempotencyKey) {
        SandboxResult processed = responsesByOperation.get(operationKey(merchantAccount, idempotencyKey));
        return answer(processed != null ? processed : new SandboxResult("not_found", null, null));
    }

    /** What the PSP actually paid back on an authorization: lets tests compare it with what payment_db recorded. */
    public long refundedMinor(String authorizationId) {
        return refundedMinorByAuthorization.getOrDefault(authorizationId, 0L);
    }

    /**
     * While true, every call is processed and memoized as usual, but its answer is lost on the way back (we get a
     * technical error). A later call with the same idempotency key gets the real, first result.
     */
    public void loseResponses(boolean lose) {
        this.losingResponses = lose;
    }

    private SandboxResult answer(SandboxResult processed) {
        return losingResponses ? new SandboxResult("error", null, "response_lost", true) : processed;
    }

    private static String operationKey(String merchantAccount, String idempotencyKey) {
        return merchantAccount + "|" + idempotencyKey;
    }

    private static SandboxResult approved(String prefix) {
        return new SandboxResult("approved", prefix + "_" + UUID.randomUUID(), null);
    }
}
