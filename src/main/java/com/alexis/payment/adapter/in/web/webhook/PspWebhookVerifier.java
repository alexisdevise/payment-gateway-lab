package com.alexis.payment.adapter.in.web.webhook;

import com.alexis.payment.domain.port.in.HandlePspEventUseCase.PspEvent;

/**
 * Webhook side of one PSP (docs/adr/0008): checks the signature of a delivery on its raw bytes, then maps its wire
 * format to a connector-neutral {@link PspEvent}. One implementation per PSP whose webhooks are enabled; the endpoint
 * answers 404 for every other PSP code.
 *
 * <p>{@link #precheck} runs on the header alone, before the body is read; {@link #verify} then runs on the bytes exactly
 * as received: nothing is parsed before the signature is known to be valid.
 */
public interface PspWebhookVerifier {

    /** PSP code of the path {@code /api/v1/psp/{pspCode}/webhooks}, same as the payments' {@code psp_code}. */
    String pspCode();

    /** Name of the header carrying the signature. */
    String signatureHeader();

    /** Largest body accepted, in bytes: a longer one is refused (413) before any signature or JSON work. */
    int maxBodyBytes();

    /**
     * Everything that can be checked without the body: header present, strictly formed, signed timestamp inside the
     * window. Called BEFORE the body is read: a request failing it is refused without reading a byte of its body.
     *
     * @param signature value of {@link #signatureHeader()}, null when absent
     */
    SignatureCheck precheck(String signature);

    /**
     * The full check (the pre-check again, then the HMAC over the raw body).
     *
     * @param signature value of {@link #signatureHeader()}, null when absent
     * @param body      raw body bytes, at most {@link #maxBodyBytes()}
     */
    SignatureCheck verify(String signature, byte[] body);

    /**
     * Only called with a body {@link #verify} accepted.
     *
     * @throws MalformedWebhookException the PSP signed something we cannot read (400, the PSP must fix it)
     */
    PspEvent parse(byte[] body);

    /** Result of {@link #verify}. Each failure is a bounded metric / log reason. */
    enum SignatureCheck {
        VALID(null),
        MISSING("missing_signature"),
        /** Malformed header or no signature matching any active secret. */
        INVALID("invalid_signature"),
        /** Signed timestamp outside the tolerance window, in the past (replay) or in the future. */
        STALE("stale_timestamp");

        private final String reason;

        SignatureCheck(String reason) {
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}
