package com.alexis.payment.adapter.in.web.webhook.acquirerb;

import com.alexis.payment.adapter.in.web.webhook.MalformedWebhookException;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookVerifier;
import com.alexis.payment.adapter.psp.acquirerb.AcquirerBCodes;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.PspEvent;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Webhooks of the fictional acquirer {@value AcquirerBCodes#PSP_CODE} (docs/adr/0008).
 *
 * <h2>Signature</h2>
 * Header {@value #SIGNATURE_HEADER}{@code : t=<epochSeconds>,v1=<hex>[,v1=<hex>]}: {@code t} 1..12 digits, each
 * {@code v1} 64 lowercase hex characters (at most {@value #MAX_SIGNATURES}: the acquirer signs with each of its active
 * secrets during a rotation), no spaces, nothing else. {@code v1} = HMAC-SHA256, keyed with the webhook secret
 * (distinct from the request-signing secret), over the bytes
 * <pre>{@code <t, ASCII digits exactly as in the header> 0x0A <raw body bytes>}</pre>
 * computed on the body exactly as received, before any parsing. Accepted when ANY {@code v1} equals the HMAC of ANY
 * active secret (current, then previous: rotation), compared with {@link MessageDigest#isEqual} (constant time)
 * without early exit, AND {@code |now - t| <= tolerance} (a replay of an old delivery, or a timestamp in the future,
 * is refused even when correctly signed). Replays inside the window are absorbed by the event-id de-duplication.
 *
 * <h2>Event</h2>
 * <pre>{@code
 * {"event_id": "evt_...", "type": "authorization|capture|reversal|refund", "outcome": "approved|declined",
 *  "merchant_account": "...", "merchant_reference": "<our PSP idempotency key>", "psp_reference": "pay_|op_...",
 *  "amount": {"value": 4990, "currency": "EUR"}, "refusal_code": 100, "created_at": "2026-11-30T10:00:00Z"}
 * }</pre>
 * {@code psp_reference} is required when approved (the acquirer's payment id for an authorization, the operation id
 * otherwise); {@code refusal_code} is optional and mapped to our bounded codes ({@link AcquirerBCodes#REFUSALS}).
 * Unknown fields are ignored (the acquirer may add some); wrong types, missing fields, a fractional amount or an
 * unknown type / outcome are a {@link MalformedWebhookException}.
 */
public class AcquirerBWebhookVerifier implements PspWebhookVerifier {

    public static final String SIGNATURE_HEADER = "X-AcqB-Webhook-Signature";
    static final int MAX_SIGNATURES = 3;

    private static final String HMAC = "HmacSHA256";
    private static final int MAX_HEADER_LENGTH = 16 + MAX_SIGNATURES * 68;
    private static final Pattern TIMESTAMP = Pattern.compile("[0-9]{1,12}");
    private static final Pattern HEX_SIGNATURE = Pattern.compile("[0-9a-f]{64}");

    private final List<SecretKeySpec> keys;
    private final Duration tolerance;
    private final int maxBodyBytes;
    private final Clock clock;
    private final JsonMapper jsonMapper;

    /**
     * @param secrets active secrets, current first; copied into {@link SecretKeySpec}s (the caller wipes its arrays)
     */
    public AcquirerBWebhookVerifier(List<byte[]> secrets, Duration tolerance, int maxBodyBytes, Clock clock,
                                    JsonMapper jsonMapper) {
        if (secrets.isEmpty() || secrets.size() > 2) {
            throw new IllegalArgumentException("One current and at most one previous webhook secret");
        }
        this.keys = secrets.stream().map(s -> new SecretKeySpec(s, HMAC)).toList();
        this.tolerance = Objects.requireNonNull(tolerance, "tolerance");
        this.maxBodyBytes = maxBodyBytes;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
    }

    @Override
    public String pspCode() {
        return AcquirerBCodes.PSP_CODE;
    }

    @Override
    public String signatureHeader() {
        return SIGNATURE_HEADER;
    }

    @Override
    public int maxBodyBytes() {
        return maxBodyBytes;
    }

    // ------------------------------------------------------------------ signature

    @Override
    public SignatureCheck precheck(String header) {
        return parseHeader(header).check();
    }

    @Override
    public SignatureCheck verify(String header, byte[] body) {
        ParsedHeader parsed = parseHeader(header);
        if (parsed.check() != SignatureCheck.VALID) {
            return parsed.check();
        }
        boolean match = false;
        for (SecretKeySpec key : keys) {
            byte[] expected = hmac(key, parsed.timestamp(), body);
            for (byte[] candidate : parsed.candidates()) {
                // Constant time, and no early exit: neither the matching secret nor a common prefix leaks.
                match |= MessageDigest.isEqual(expected, candidate);
            }
        }
        return match ? SignatureCheck.VALID : SignatureCheck.INVALID;
    }

    /** Header only: format and time window. VALID here means "worth reading the body", nothing more. */
    private ParsedHeader parseHeader(String header) {
        if (header == null || header.isEmpty()) {
            return ParsedHeader.failed(SignatureCheck.MISSING);
        }
        if (header.length() > MAX_HEADER_LENGTH) {
            return ParsedHeader.failed(SignatureCheck.INVALID);
        }
        String timestamp = null;
        List<byte[]> candidates = new ArrayList<>();
        for (String part : header.split(",", -1)) {
            int eq = part.indexOf('=');
            String name = eq < 0 ? part : part.substring(0, eq);
            String value = eq < 0 ? "" : part.substring(eq + 1);
            if (name.equals("t") && timestamp == null && TIMESTAMP.matcher(value).matches()) {
                timestamp = value;
            } else if (name.equals("v1") && candidates.size() < MAX_SIGNATURES
                    && HEX_SIGNATURE.matcher(value).matches()) {
                candidates.add(HexFormat.of().parseHex(value));
            } else {
                return ParsedHeader.failed(SignatureCheck.INVALID); // unknown part, duplicate t, too many / bad v1
            }
        }
        if (timestamp == null || candidates.isEmpty()) {
            return ParsedHeader.failed(SignatureCheck.INVALID);
        }
        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - Long.parseLong(timestamp)) > tolerance.toSeconds()) {
            return ParsedHeader.failed(SignatureCheck.STALE);
        }
        return new ParsedHeader(SignatureCheck.VALID, timestamp, candidates);
    }

    private record ParsedHeader(SignatureCheck check, String timestamp, List<byte[]> candidates) {
        static ParsedHeader failed(SignatureCheck check) {
            return new ParsedHeader(check, null, List.of());
        }
    }

    /** HMAC-SHA256 of {@code timestamp + "\n" + body}. Package-private: tests sign with it. */
    static byte[] hmac(SecretKeySpec key, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance(HMAC); // not thread-safe: one per call
            mac.init(key);
            mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '\n');
            mac.update(body);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    // ------------------------------------------------------------------ event

    @Override
    public PspEvent parse(byte[] body) {
        JsonNode root;
        try {
            root = jsonMapper.readTree(body);
        } catch (JacksonException e) {
            // Jackson's message may quote the body: not kept.
            throw new MalformedWebhookException("Body is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new MalformedWebhookException("Body must be a JSON object");
        }
        OperationType operation = switch (text(root, "type")) {
            case "authorization" -> OperationType.AUTHORIZATION;
            case "capture" -> OperationType.CAPTURE;
            case "reversal" -> OperationType.VOID;
            case "refund" -> OperationType.REFUND;
            default -> throw new MalformedWebhookException("Unknown type");
        };
        PspResponse outcome = switch (text(root, "outcome")) {
            case "approved" -> new PspResponse.Approved(reference(text(root, "psp_reference")));
            case "declined" -> new PspResponse.Declined(refusal(root.get("refusal_code")));
            default -> throw new MalformedWebhookException("Unknown outcome");
        };
        JsonNode amount = root.get("amount");
        if (amount == null || !amount.isObject()) {
            throw new MalformedWebhookException("amount must be an object");
        }
        JsonNode value = amount.get("value");
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new MalformedWebhookException("amount.value must be an integer in minor units");
        }
        Money money;
        try {
            money = Money.of(value.longValue(), text(amount, "currency"));
        } catch (IllegalArgumentException e) {
            throw new MalformedWebhookException("amount must be >= 0 with an ISO-4217 currency");
        }
        Instant createdAt;
        try {
            createdAt = Instant.parse(text(root, "created_at"));
        } catch (DateTimeParseException e) {
            throw new MalformedWebhookException("created_at must be an ISO-8601 instant");
        }
        try {
            return new PspEvent(AcquirerBCodes.PSP_CODE, text(root, "event_id"), operation,
                    text(root, "merchant_account"), text(root, "merchant_reference"), money, outcome, createdAt);
        } catch (IllegalArgumentException | NullPointerException e) {
            // Our own messages: field name and pattern only, never the value.
            throw new MalformedWebhookException("Invalid event: " + e.getMessage());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            throw new MalformedWebhookException(field + " must be a string");
        }
        return value.stringValue();
    }

    private static PspReference reference(String value) {
        try {
            return new PspReference(value);
        } catch (IllegalArgumentException e) {
            throw new MalformedWebhookException("Invalid psp_reference");
        }
    }

    private static String refusal(JsonNode code) {
        if (code == null || code.isNull()) {
            return AcquirerBCodes.UNSPECIFIED_REFUSAL;
        }
        if (!code.isIntegralNumber() || !code.canConvertToInt()) {
            throw new MalformedWebhookException("refusal_code must be an integer");
        }
        return AcquirerBCodes.REFUSALS.getOrDefault(code.intValue(), AcquirerBCodes.UNSPECIFIED_REFUSAL);
    }
}
