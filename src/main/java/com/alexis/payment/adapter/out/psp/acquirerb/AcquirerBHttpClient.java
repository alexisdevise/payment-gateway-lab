package com.alexis.payment.adapter.out.psp.acquirerb;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * HTTP client of the fictional acquirer "acquirer_b" (JSON), on Spring's {@link RestClient} and the JDK
 * {@link HttpClient}. Transport only: it checks the shape of the answers, {@link AcquirerBPspConnector} gives them a
 * meaning.
 *
 * <h2>Wire format</h2>
 * JSON is snake_case, null fields omitted, unknown fields ignored. Amounts are objects
 * {@code {"value": <long, minor units>, "currency": "EUR"}}. Every POST carries {@code Idempotency-Key} (the key the
 * application built: {@code <paymentId>:authorize}, {@code <paymentId>:capture:...}); the acquirer returns the CURRENT
 * state of the resource it created for an account + key it already processed (not a frozen copy of its first answer).
 * <pre>
 * POST /v2/payments                         {account, merchant_reference, amount, capture_mode: "manual",
 *                                            payment_method: {token}, shopper: {email, name, country},
 *                                            order_reference}  -&gt; payment
 * POST /v2/payments/{pspId}/captures        {account, amount}  -&gt; operation
 * POST /v2/payments/{pspId}/reversals       {account}          -&gt; operation
 * POST /v2/payments/{pspId}/refunds         {account, amount}  -&gt; operation
 * GET  /v2/payments?merchant_reference=..&amp;account=..                    -&gt; {data: [payment]}
 * GET  /v2/payments/{pspId}/operations?idempotency_key=..&amp;account=..    -&gt; {data: [operation]}
 *
 * payment:   {id, merchant_reference, status: "authorized" | "refused" | "received" | other, refusal_code}
 * operation: {id, type: "captures" | "reversals" | "refunds", idempotency_key, status: "succeeded" | "refused" |
 *             "received" | other, refusal_code}
 * </pre>
 * {@code received}: accepted, final result later (asynchronous refunds, sometimes captures).
 *
 * <p>Search results are not trusted blindly: a payment whose {@code merchant_reference} is not the one searched, or an
 * operation whose {@code idempotency_key} (when returned) is not the one searched, is a bad answer (a lookup must
 * never resolve one payment with another one's outcome). The operation {@code type} is checked by the connector,
 * which knows which follow-up the key names.
 *
 * <h2>Request signature</h2>
 * Every request carries {@value #TIMESTAMP_HEADER} (Unix seconds) and {@value #SIGNATURE_HEADER}
 * {@code v1=<lowercase hex HMAC-SHA256>} over the UTF-8 bytes of
 * {@code <timestamp> "\n" <METHOD> "\n" <raw path>[?<raw query>] "\n" <Idempotency-Key> "\n"} followed by the exact
 * body bytes (key line and body empty for a GET). The Idempotency-Key is signed: a key rewritten on the way could
 * turn a replay into a second execution, or a second request into a replay. It is computed in a request
 * interceptor, on the URI, key and bytes actually sent. The acquirer rejects a wrong
 * signature or a timestamp off by more than 5 minutes with a 401 (a 4xx: our fault, never a decline). The secret
 * comes from a file ({@link AcquirerBProperties#readSigningSecret()}), lives only in a {@link SecretKeySpec} here, and
 * is never logged. Nothing is compared to a secret on our side (the acquirer verifies); its stub uses a constant-time
 * comparison.
 *
 * <h2>Error mapping</h2>
 * Anything that is not a well-formed answer is a {@link Reply.Failure} (outcome unknown, the connector maps it to
 * Unavailable): 5xx, 429, read / connect timeout, connection refused, a body stalling after the headers (flagged
 * {@code pspFault}, counted by the circuit breaker); any other 3xx / 4xx, unparseable or oversized body, a status or
 * id outside the allow-lists, an ambiguous search (not flagged: one caller can provoke them). Logged at WARN with the
 * operation name, the HTTP status and exception class names only: never a body, a header value, a URI or an
 * exception message.
 */
public class AcquirerBHttpClient implements AutoCloseable {

    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    static final String TIMESTAMP_HEADER = "X-AcqB-Timestamp";
    static final String SIGNATURE_HEADER = "X-AcqB-Signature";
    /** Larger answers are not parsed: a result is a few hundred bytes. */
    static final int MAX_RESPONSE_BYTES = 64 * 1024;
    /** Same allow-list as the domain {@code PspReference}: acquirer-controlled bytes are stored and shown. */
    private static final Pattern PSP_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    private static final Pattern STATUS = Pattern.compile("[a-z_]{1,32}");
    private static final String HMAC = "HmacSHA256";

    private static final Logger log = LoggerFactory.getLogger(AcquirerBHttpClient.class);

    /** Own mapper: the wire format must not change with the application's spring.jackson settings. */
    private static final JsonMapper WIRE = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(JsonInclude.Include.NON_NULL))
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    /** What the acquirer answered, checked for shape only. */
    public sealed interface Reply {
        /**
         * One payment or operation; {@code id} matches the PSP reference allow-list when present. {@code type}: the
         * operation type as sent by the acquirer ({@code null} for a payment), checked by the connector on lookups.
         */
        record Resource(String id, String status, Integer refusalCode, String type) implements Reply {
        }

        /** A search answered an empty list: the acquirer states it has no such resource on that account. */
        record NoMatch() implements Reply {
        }

        /** Outcome unknown. {@code pspFault}: the acquirer itself is down or overloaded (5xx, 429, timeout, I/O). */
        record Failure(String reason, boolean pspFault) implements Reply {
        }
    }

    private final HttpClient httpClient;
    private final RestClient restClient;
    private final SecretKeySpec signingKey;
    private final Clock clock;

    /**
     * @param signingSecret copied into a {@link SecretKeySpec}; the caller wipes its array afterwards (best effort,
     *                      {@link AcquirerBProperties#readSigningSecret()})
     */
    public AcquirerBHttpClient(URI baseUrl, Duration connectTimeout, Duration readTimeout, byte[] signingSecret,
                               Clock clock) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        Objects.requireNonNull(signingSecret, "signingSecret");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.signingKey = new SecretKeySpec(signingSecret, HMAC);
        // Same transport rules as the sandbox: redirects never followed (a 3xx is an error, a signed request never
        // leaves the host), no proxy whatever the JVM proxy properties say.
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(baseUrl.toString())
                .requestInterceptor(this::sign)
                .build();
    }

    // ------------------------------------------------------------------ calls

    public Reply createPayment(CreatePayment body, String idempotencyKey) {
        return post("authorize", idempotencyKey, body, client -> client.post().uri("/v2/payments"));
    }

    public Reply capture(String pspId, String account, long amountMinor, String currency, String idempotencyKey) {
        return post("capture", idempotencyKey, new AmountRequest(account, new Amount(amountMinor, currency)),
                client -> client.post().uri("/v2/payments/{id}/captures", pspId));
    }

    public Reply reverse(String pspId, String account, String idempotencyKey) {
        return post("void", idempotencyKey, new AccountRequest(account),
                client -> client.post().uri("/v2/payments/{id}/reversals", pspId));
    }

    public Reply refund(String pspId, String account, long amountMinor, String currency, String idempotencyKey) {
        return post("refund", idempotencyKey, new AmountRequest(account, new Amount(amountMinor, currency)),
                client -> client.post().uri("/v2/payments/{id}/refunds", pspId));
    }

    /** The payment created with {@code merchantReference} on {@code account}, from the acquirer's payment records. */
    public Reply findPayment(String account, String merchantReference) {
        return search("lookup", client -> client.get().uri(uri -> uri.path("/v2/payments")
                .queryParam("merchant_reference", "{ref}")
                .queryParam("account", "{account}")
                .build(merchantReference, account)),
                found -> merchantReference.equals(found.merchantReference()));
    }

    /** The follow-up sent under {@code idempotencyKey} on payment {@code pspId}, from the acquirer's records. */
    public Reply findOperation(String account, String pspId, String idempotencyKey) {
        return search("lookup", client -> client.get().uri(uri -> uri.path("/v2/payments/{id}/operations")
                .queryParam("idempotency_key", "{key}")
                .queryParam("account", "{account}")
                .build(pspId, idempotencyKey, account)),
                found -> found.idempotencyKey() == null || idempotencyKey.equals(found.idempotencyKey()));
    }

    @Override
    public void close() {
        httpClient.close();
    }

    // ------------------------------------------------------------------ signature

    private ClientHttpResponse sign(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        String timestamp = Long.toString(clock.instant().getEpochSecond());
        URI uri = request.getURI();
        String target = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        String key = request.getHeaders().getFirst(IDEMPOTENCY_KEY_HEADER);
        request.getHeaders().set(TIMESTAMP_HEADER, timestamp);
        request.getHeaders().set(SIGNATURE_HEADER, "v1=" + signature(timestamp, request.getMethod().name(), target,
                key == null ? "" : key, body));
        return execution.execute(request, body);
    }

    /** {@code <timestamp>\n<METHOD>\n<target>\n<idempotencyKey>\n} + body, HMAC-SHA256, lowercase hex. */
    String signature(String timestamp, String method, String target, String idempotencyKey, byte[] body) {
        try {
            Mac mac = Mac.getInstance(HMAC); // not thread-safe: one per request
            mac.init(signingKey);
            mac.update((timestamp + "\n" + method + "\n" + target + "\n" + idempotencyKey + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException e) {
            // A JVM without it: our problem, not the PSP's.
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    // ------------------------------------------------------------------ exchange

    private Reply post(String operation, String idempotencyKey, Object body,
                       Function<RestClient, RestClient.RequestBodySpec> target) {
        byte[] json;
        try {
            json = WIRE.writeValueAsBytes(body);
        } catch (RuntimeException e) {
            log.warn("Acquirer B {} request not serializable: {}", operation, e.getClass().getSimpleName());
            return new Reply.Failure("psp_request_error", false);
        }
        RawResponse response;
        try {
            response = target.apply(restClient)
                    .header(IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(json)
                    .exchange((request, raw) -> RawResponse.read(raw.getStatusCode(), raw.getBody()));
        } catch (RuntimeException e) { // RestClientException, and anything the JDK client throws unwrapped
            return transportError(operation, e);
        } finally {
            Arrays.fill(json, (byte) 0); // best effort: the authorize body holds the shopper data
        }
        Reply rejected = rejected(operation, response);
        if (rejected != null) {
            return rejected;
        }
        return resource(operation, parse(response.body(), WireResource.class));
    }

    private Reply search(String operation, Function<RestClient, RestClient.RequestHeadersSpec<?>> target,
                         Predicate<WireResource> matchesQuery) {
        RawResponse response;
        try {
            response = target.apply(restClient)
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange((request, raw) -> RawResponse.read(raw.getStatusCode(), raw.getBody()));
        } catch (RuntimeException e) {
            return transportError(operation, e);
        }
        Reply rejected = rejected(operation, response);
        if (rejected != null) {
            return rejected;
        }
        WireList list = parse(response.body(), WireList.class);
        if (list == null || list.data() == null) {
            log.warn("Acquirer B {} answered HTTP {} with an unreadable body", operation, response.status().value());
            return new Reply.Failure("psp_bad_response", false);
        }
        return switch (list.data().size()) {
            case 0 -> new Reply.NoMatch(); // an explicit empty list, never a bare 404
            case 1 -> {
                WireResource found = list.data().getFirst();
                if (found == null || !matchesQuery.test(found)) {
                    // The acquirer answered about something else than what was asked: never Found / NotFound.
                    log.warn("Acquirer B {} answered a resource that does not match the search", operation);
                    yield new Reply.Failure("psp_bad_response", false);
                }
                yield resource(operation, found);
            }
            default -> {
                log.warn("Acquirer B {} answered {} matches for one reference", operation, list.data().size());
                yield new Reply.Failure("psp_ambiguous_lookup", false);
            }
        };
    }

    /** Non-2xx: 5xx / 429 are the acquirer's fault, any other 3xx / 4xx is ours (never a decline). */
    private static Reply rejected(String operation, RawResponse response) {
        int status = response.status().value();
        if (response.status().is2xxSuccessful()) {
            return null;
        }
        if (response.status().is5xxServerError() || status == 429) {
            log.warn("Acquirer B {} answered HTTP {}: outcome unknown", operation, status);
            return new Reply.Failure("psp_http_" + status, true);
        }
        log.warn("Acquirer B {} rejected the request with HTTP {}", operation, status);
        return new Reply.Failure("psp_http_" + status, false);
    }

    private static Reply resource(String operation, WireResource resource) {
        if (resource == null || resource.status() == null || !STATUS.matcher(resource.status()).matches()
                || (resource.id() != null && !PSP_ID.matcher(resource.id()).matches())) {
            log.warn("Acquirer B {} answered an unreadable or invalid resource", operation);
            return new Reply.Failure("psp_bad_response", false);
        }
        return new Reply.Resource(resource.id(), resource.status(), resource.refusalCode(), resource.type());
    }

    /**
     * Any failure of the call itself: outcome unknown. A body breaking off after the headers counts as a timeout (the
     * acquirer received the request). Only an I/O failure is the acquirer's fault; anything else thrown by the client
     * (a header value it rejects, a bug of ours) is never counted against it.
     */
    private static Reply transportError(String operation, RuntimeException e) {
        boolean timeout = hasCause(e, HttpTimeoutException.class) || hasCause(e, BodyReadException.class);
        boolean io = timeout || hasCause(e, IOException.class);
        // Exception class names only: messages quote the URI, which holds the PSP id and our payment id.
        log.warn("Acquirer B {} failed: {} ({})", operation,
                timeout ? "timeout" : io ? "transport error" : "client error", rootCause(e).getClass().getSimpleName());
        if (!io) {
            return new Reply.Failure("psp_client_error", false);
        }
        return new Reply.Failure(timeout ? "psp_timeout" : "psp_unreachable", true);
    }

    private static <T> T parse(byte[] body, Class<T> type) {
        if (body == null || body.length == 0 || body.length > MAX_RESPONSE_BYTES) {
            return null;
        }
        try {
            return WIRE.readValue(body, type);
        } catch (RuntimeException e) { // JacksonException: unchecked in Jackson 3; its message quotes the body
            return null;
        }
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    private static Throwable rootCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }

    /** Status + at most {@link #MAX_RESPONSE_BYTES} + 1 bytes: parsed outside the exchange, after the stream is closed. */
    private record RawResponse(HttpStatusCode status, byte[] body) {
        static RawResponse read(HttpStatusCode status, InputStream body) throws IOException {
            if (body == null) {
                return new RawResponse(status, new byte[0]);
            }
            try { // the status line and headers are in: a failure from here on is past the headers
                return new RawResponse(status, body.readNBytes(MAX_RESPONSE_BYTES + 1));
            } catch (IOException e) {
                throw new BodyReadException(e);
            }
        }
    }

    /** The headers arrived, the body did not (stalled past read-timeout, or reset): marks a timeout. */
    private static final class BodyReadException extends IOException {
        BodyReadException(IOException cause) {
            super(cause.getClass().getSimpleName(), cause);
        }
    }

    // --- Wire format (snake_case through WIRE) ---

    public record Amount(long value, String currency) {
    }

    public record PaymentMethod(String token) {
        @Override
        public String toString() {
            return "PaymentMethod[REDACTED]";
        }
    }

    public record Shopper(String email, String name, String country) {
        @Override
        public String toString() {
            return "Shopper[REDACTED]";
        }
    }

    /** Body of {@code POST /v2/payments}: the only request that carries shopper data. */
    public record CreatePayment(String account, String merchantReference, Amount amount, String captureMode,
                                PaymentMethod paymentMethod, Shopper shopper, String orderReference) {
        @Override
        public String toString() {
            return "CreatePayment[account=" + account + ", merchantReference=" + merchantReference + ", amount="
                    + amount + ", shopper=REDACTED]";
        }
    }

    record AmountRequest(String account, Amount amount) {
    }

    record AccountRequest(String account) {
    }

    record WireResource(String id, String status, Integer refusalCode, String type, String merchantReference,
                        String idempotencyKey) {
    }

    record WireList(List<WireResource> data) {
    }
}
