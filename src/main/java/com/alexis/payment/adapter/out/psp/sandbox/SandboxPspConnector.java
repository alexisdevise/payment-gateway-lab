package com.alexis.payment.adapter.out.psp.sandbox;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.ConsumerPayload;
import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspApi.AuthorizeCall;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspApi.SandboxResult;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Anti-corruption layer for the "SANDBOX" PSP. This is the ONLY place where the consumer payload is decrypted:
 * decrypt -> map to the PSP contract -> call -> drop. Plaintext is never stored, never logged.
 */
public class SandboxPspConnector implements PspConnector {

    public static final String PSP_CODE = "SANDBOX";
    private static final Logger log = LoggerFactory.getLogger(SandboxPspConnector.class);

    private final AesGcmPayloadCipher cipher;
    private final JsonMapper jsonMapper;
    private final SandboxPspApi api;

    public SandboxPspConnector(AesGcmPayloadCipher cipher, JsonMapper jsonMapper, SandboxPspApi api) {
        this.cipher = cipher;
        this.jsonMapper = jsonMapper;
        this.api = api;
    }

    @Override
    public String pspCode() {
        return PSP_CODE;
    }

    @Override
    public PspResponse authorize(AuthorizationRequest request) {
        AuthorizeCall call;
        try {
            call = toAuthorizeCall(request, decrypt(request));
        } catch (RuntimeException e) {
            // JacksonException (unchecked since Jackson 3), PayloadDecryptionException, and any other RuntimeException
            // as a safety net: any failure before the PSP call must decline the payment, not leave it INITIATED. Only
            // the class name is logged: exception messages (Jackson's in particular) may quote payload content.
            log.warn("Consumer payload rejected for payment {}: {}", request.paymentId(), e.getClass().getSimpleName());
            return new PspResponse.Declined(INVALID_CONSUMER_PAYLOAD);
        }
        return toResponse(api.authorize(call));
    }

    private static AuthorizeCall toAuthorizeCall(AuthorizationRequest request, ConsumerPayload consumer) {
        ConsumerPayload.Customer customer = consumer.customer();
        return new AuthorizeCall(
                request.contract().merchantAccountRef(),
                request.amount().amountMinor(),
                request.amount().currency().getCurrencyCode(),
                request.pspToken().value(),
                customer == null ? null : customer.email(),
                customer == null ? null : holderName(customer.firstName(), customer.lastName()),
                consumer.billingAddress() == null ? null : consumer.billingAddress().countryCode(),
                consumer.orderReference(),
                request.pspIdempotencyKey());
    }

    /** Avoids sending "null null" or "John null" to the PSP when name parts are missing. */
    private static String holderName(String firstName, String lastName) {
        String joined = Stream.of(firstName, lastName)
                .filter(part -> part != null && !part.isBlank())
                .map(String::strip)
                .collect(Collectors.joining(" "));
        return joined.isEmpty() ? null : joined;
    }

    @Override
    public PspResponse capture(PspContract contract, PspReference authorization, Money amount, String key) {
        return toResponse(api.capture(contract.merchantAccountRef(), authorization.value(), amount.amountMinor(),
                amount.currency().getCurrencyCode(), key));
    }

    @Override
    public PspResponse voidAuthorization(PspContract contract, PspReference authorization, String key) {
        return toResponse(api.cancel(contract.merchantAccountRef(), authorization.value(), key));
    }

    @Override
    public PspResponse refund(PspContract contract, PspReference authorization, Money amount, String key) {
        return toResponse(api.refund(contract.merchantAccountRef(), authorization.value(), amount.amountMinor(),
                amount.currency().getCurrencyCode(), key));
    }

    @Override
    public PspLookup lookup(PspContract contract, String key) {
        SandboxResult result = api.findOperation(contract.merchantAccountRef(), key);
        if (result != null && "not_found".equals(result.status())) {
            return new PspLookup.NotFound();
        }
        return switch (toResponse(result)) {
            case PspResponse.Unavailable unavailable ->
                    new PspLookup.Unavailable(unavailable.reason(), unavailable.pspFault());
            case PspResponse outcome -> new PspLookup.Found(outcome);
        };
    }

    private ConsumerPayload decrypt(AuthorizationRequest request) {
        byte[] plaintext = cipher.decrypt(request.encryptedPayload(),
                AesGcmPayloadCipher.associatedData(request.merchantId(), request.idempotencyKey()));
        try {
            return jsonMapper.readValue(plaintext, ConsumerPayload.class);
        } finally {
            Arrays.fill(plaintext, (byte) 0); // best effort: shorten the plaintext lifetime in heap
        }
    }

    private static PspResponse toResponse(SandboxResult result) {
        if (result == null) {
            return new PspResponse.Unavailable("empty_response"); // our transport's fault, not the PSP's
        }
        return switch (result.status()) {
            case "approved" -> new PspResponse.Approved(new PspReference(result.pspReference()));
            case "refused" -> new PspResponse.Declined(result.refusalReason());
            // "error" (pspDown set by the transport for 5xx / 429 / timeout / transport only), pending, anything new
            default -> new PspResponse.Unavailable(result.refusalReason(), null, result.pspDown());
        };
    }
}
