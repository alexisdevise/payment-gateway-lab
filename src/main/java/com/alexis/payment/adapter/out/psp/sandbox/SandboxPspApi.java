package com.alexis.payment.adapter.out.psp.sandbox;

/**
 * The PSP's own API contract (what an HTTP client would call). Kept as an interface so the connector mapping
 * (including what plaintext reaches the PSP) is unit-testable with a capturing fake.
 */
public interface SandboxPspApi {

    SandboxResult authorize(AuthorizeCall call);

    SandboxResult capture(String merchantAccount, String authorizationId, long amountMinor, String currency,
                          String idempotencyKey);

    SandboxResult cancel(String merchantAccount, String authorizationId, String idempotencyKey);

    SandboxResult refund(String merchantAccount, String authorizationId, long amountMinor, String currency,
                         String idempotencyKey);

    /**
     * Status of the operation sent under {@code idempotencyKey}: "approved" / "refused" with the result it got,
     * "not_found" if the PSP never processed it, "error" if the lookup itself failed.
     */
    SandboxResult findOperation(String merchantAccount, String idempotencyKey);

    /** PSP-specific request built from the decrypted consumer payload. */
    record AuthorizeCall(String merchantAccount, long amountMinor, String currency, String paymentMethodToken,
                         String shopperEmail, String shopperName, String billingCountry, String merchantOrderRef,
                         String idempotencyKey) {
        @Override
        public String toString() {
            return "AuthorizeCall[merchantAccount=" + merchantAccount + ", amount=" + amountMinor + " " + currency
                    + ", shopper=REDACTED]";
        }
    }

    /**
     * @param status  "approved", "refused", "not_found" (lookup only) or "error" (as a real PSP would send it)
     * @param pspDown with "error" only: the PSP itself is down or overloaded (5xx, 429, timeout, transport error), as
     *                opposed to a request it rejected (3xx / 4xx) or an answer we could not read. Only the former may
     *                be counted by the circuit breaker ({@code PspResponse.Unavailable#pspFault})
     */
    record SandboxResult(String status, String pspReference, String refusalReason, boolean pspDown) {
        public SandboxResult(String status, String pspReference, String refusalReason) {
            this(status, pspReference, refusalReason, false);
        }
    }
}
