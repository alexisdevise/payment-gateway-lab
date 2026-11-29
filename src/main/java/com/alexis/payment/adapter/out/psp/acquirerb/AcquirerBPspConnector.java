package com.alexis.payment.adapter.out.psp.acquirerb;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.ConsumerPayload;
import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpClient.Amount;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpClient.CreatePayment;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpClient.PaymentMethod;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpClient.Reply;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpClient.Shopper;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.out.PspAdapterPort.AuthorizationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Anti-corruption layer for the fictional acquirer {@value #PSP_CODE} (wire format: {@link AcquirerBHttpClient}). Like
 * the sandbox connector, the ONLY other place where the consumer payload is decrypted: decrypt -> map -> call -> drop.
 *
 * <h2>How the port maps onto this acquirer</h2>
 * <ul>
 *   <li>authorize: creates a payment intent with manual capture, {@code merchant_reference} = our payment id, and
 *       {@code Idempotency-Key} = the port's key. The acquirer's payment id is the {@link PspReference} stored on the
 *       payment, and every follow-up targets it ({@code /v2/payments/{pspId}/captures|reversals|refunds});</li>
 *   <li>void: a {@code reversal};</li>
 *   <li>status {@code received} (accepted, final result later; refunds and sometimes captures): Unavailable WITHOUT
 *       pspFault, never Approved. The claim stays, and the reconciliation job resolves it later: a replay with the
 *       same key gets the operation's current status, a lookup past max-age reads it from the acquirer's records;</li>
 *   <li>numeric {@code refusal_code}: mapped to our bounded failure codes ({@link #REFUSALS}), anything unknown to
 *       {@value #UNSPECIFIED_REFUSAL};</li>
 *   <li>lookup: the port gives the PSP idempotency key only. Every key the application builds starts with our payment
 *       id ({@code <paymentId>:authorize}, {@code <paymentId>:capture:...}), which is the {@code merchant_reference}
 *       of the payment: the lookup searches the acquirer's payment records by that reference on the account, then,
 *       for a follow-up key, the payment's operations by idempotency key. No payment with that reference on that
 *       account: NotFound (no authorization, so no follow-up either); an empty operation list: NotFound; a key not
 *       starting with a payment id: Unavailable (never NotFound). A search answer about another payment or another
 *       operation (merchant reference, idempotency key or operation type not the ones asked for): Unavailable, never
 *       Found / NotFound. See ADR-0007.</li>
 * </ul>
 */
public class AcquirerBPspConnector implements PspConnector {

    public static final String PSP_CODE = "acquirer_b";
    static final String UNSPECIFIED_REFUSAL = "psp_refused";
    /** Accepted, final result later: the claim stays and is resolved by the reconciliation job. */
    static final String RECEIVED = "psp_received";

    /** Bounded set of failure codes stored as failure_code: the acquirer's numeric codes never reach the DB as is. */
    static final Map<Integer, String> REFUSALS = Map.of(
            100, "card_declined",
            101, "insufficient_funds",
            102, "expired_card",
            103, "suspected_fraud",
            104, "invalid_payment_method",
            200, "authorization_expired",
            201, "amount_exceeds_authorization",
            202, "amount_exceeds_captured");

    private static final Logger log = LoggerFactory.getLogger(AcquirerBPspConnector.class);

    private final AesGcmPayloadCipher cipher;
    private final JsonMapper jsonMapper;
    private final AcquirerBHttpClient client;

    public AcquirerBPspConnector(AesGcmPayloadCipher cipher, JsonMapper jsonMapper, AcquirerBHttpClient client) {
        this.cipher = cipher;
        this.jsonMapper = jsonMapper;
        this.client = client;
    }

    @Override
    public String pspCode() {
        return PSP_CODE;
    }

    @Override
    public PspResponse authorize(AuthorizationRequest request) {
        CreatePayment body;
        try {
            body = toCreatePayment(request, decrypt(request));
        } catch (RuntimeException e) {
            // Any failure before the call declines the payment (never left INITIATED); class name only, the messages
            // (Jackson's in particular) may quote payload content.
            log.warn("Consumer payload rejected for payment {}: {}", request.paymentId(), e.getClass().getSimpleName());
            return new PspResponse.Declined(INVALID_CONSUMER_PAYLOAD);
        }
        return paymentResponse(client.createPayment(body, request.pspIdempotencyKey()));
    }

    private static CreatePayment toCreatePayment(AuthorizationRequest request, ConsumerPayload consumer) {
        ConsumerPayload.Customer customer = consumer.customer();
        ConsumerPayload.BillingAddress address = consumer.billingAddress();
        Shopper shopper = new Shopper(customer == null ? null : customer.email(),
                customer == null ? null : holderName(customer.firstName(), customer.lastName()),
                address == null ? null : address.countryCode());
        return new CreatePayment(request.contract().merchantAccountRef(), request.paymentId().toString(),
                amount(request.amount()), "manual", new PaymentMethod(request.pspToken().value()), shopper,
                consumer.orderReference());
    }

    private static String holderName(String firstName, String lastName) {
        String joined = Stream.of(firstName, lastName)
                .filter(part -> part != null && !part.isBlank())
                .map(String::strip)
                .collect(Collectors.joining(" "));
        return joined.isEmpty() ? null : joined;
    }

    @Override
    public PspResponse capture(PspContract contract, PspReference authorization, Money amount, String key) {
        return operationResponse(client.capture(authorization.value(), contract.merchantAccountRef(),
                amount.amountMinor(), amount.currency().getCurrencyCode(), key));
    }

    @Override
    public PspResponse voidAuthorization(PspContract contract, PspReference authorization, String key) {
        return operationResponse(client.reverse(authorization.value(), contract.merchantAccountRef(), key));
    }

    @Override
    public PspResponse refund(PspContract contract, PspReference authorization, Money amount, String key) {
        return operationResponse(client.refund(authorization.value(), contract.merchantAccountRef(),
                amount.amountMinor(), amount.currency().getCurrencyCode(), key));
    }

    @Override
    public PspLookup lookup(PspContract contract, String key) {
        PaymentId paymentId = paymentIdOf(key);
        if (paymentId == null) {
            log.warn("Acquirer B lookup: PSP key does not start with a payment id");
            return new PspLookup.Unavailable("unsupported_lookup_key", false);
        }
        boolean authorization = AuthorizationRequest.pspIdempotencyKey(paymentId).equals(key);
        String expectedType = authorization ? null : operationType(key);
        if (!authorization && expectedType == null) {
            log.warn("Acquirer B lookup: PSP key names no known follow-up");
            return new PspLookup.Unavailable("unsupported_lookup_key", false);
        }
        String account = contract.merchantAccountRef();
        Reply payment = client.findPayment(account, paymentId.toString());
        if (payment instanceof Reply.NoMatch) {
            return new PspLookup.NotFound();
        }
        if (authorization) {
            return toLookup(paymentResponse(payment));
        }
        if (!(payment instanceof Reply.Resource found) || found.id() == null) {
            return toLookup(paymentResponse(payment)); // Failure, or a payment without id: unavailable
        }
        Reply operation = client.findOperation(account, found.id(), key);
        if (operation instanceof Reply.NoMatch) {
            return new PspLookup.NotFound();
        }
        if (operation instanceof Reply.Resource resource && !expectedType.equals(resource.type())) {
            // Another kind of operation under this key: never resolve a refund with a capture's outcome.
            log.warn("Acquirer B lookup answered an operation of another type");
            return new PspLookup.Unavailable("psp_bad_response", false);
        }
        return toLookup(operationResponse(operation));
    }

    /** Operation type named by a follow-up key ({@code <paymentId>:<capture|void|refund>...}), else {@code null}. */
    private static String operationType(String key) {
        String rest = key.substring(37); // after "<36-char payment id>:"
        int end = rest.indexOf(':');
        return switch (end < 0 ? rest : rest.substring(0, end)) {
            case "capture" -> "captures";
            case "void" -> "reversals";
            case "refund" -> "refunds";
            default -> null;
        };
    }

    /** Our payment id, from the start of a key the application built; {@code null} for anything else. */
    private static PaymentId paymentIdOf(String key) {
        int end = key == null ? -1 : key.indexOf(':');
        if (end < 0) {
            return null;
        }
        String prefix = key.substring(0, end);
        try {
            // Canonical text only (36 lowercase chars): what PaymentId.toString() produced when the key was built.
            PaymentId id = new PaymentId(UUID.fromString(prefix));
            return id.toString().equals(prefix) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }


    private static PspLookup toLookup(PspResponse response) {
        return switch (response) {
            case PspResponse.Unavailable unavailable ->
                    new PspLookup.Unavailable(unavailable.reason(), unavailable.pspFault());
            case PspResponse outcome -> new PspLookup.Found(outcome);
        };
    }

    private static PspResponse paymentResponse(Reply reply) {
        return response(reply, "authorized");
    }

    private static PspResponse operationResponse(Reply reply) {
        return response(reply, "succeeded");
    }

    private static PspResponse response(Reply reply, String approvedStatus) {
        return switch (reply) {
            case Reply.Failure failure -> new PspResponse.Unavailable(failure.reason(), null, failure.pspFault());
            // Only a search answers NoMatch; reaching here means a POST got one: an inconsistent answer.
            case Reply.NoMatch ignored -> new PspResponse.Unavailable("psp_bad_response");
            case Reply.Resource resource -> {
                if (approvedStatus.equals(resource.status())) {
                    yield resource.id() != null
                            ? new PspResponse.Approved(new PspReference(resource.id()))
                            : new PspResponse.Unavailable("psp_bad_response");
                }
                yield switch (resource.status()) {
                    case "refused" -> new PspResponse.Declined(refusal(resource.refusalCode()));
                    case "received" -> new PspResponse.Unavailable(RECEIVED); // outcome later: not a PSP fault
                    default -> new PspResponse.Unavailable("psp_no_final_outcome");
                };
            }
        };
    }

    private static String refusal(Integer code) {
        if (code == null) {
            return UNSPECIFIED_REFUSAL;
        }
        String mapped = REFUSALS.get(code);
        if (mapped == null) {
            // The numeric code only: bounded, not personal. Lets a new acquirer code be noticed and mapped.
            log.warn("Acquirer B refusal code {} is not mapped: stored as {}", code, UNSPECIFIED_REFUSAL);
            return UNSPECIFIED_REFUSAL;
        }
        return mapped;
    }

    private static Amount amount(Money money) {
        return new Amount(money.amountMinor(), money.currency().getCurrencyCode());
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
}
