package com.alexis.payment.adapter.out.psp.sandbox;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * {@link SandboxPspApi} over HTTP (JSON), on Spring's {@link RestClient} and the JDK {@link HttpClient}.
 *
 * <h2>Wire format</h2>
 * Every request carries {@code X-Api-Key} (the PSP API key) and, for the POSTs, {@code Idempotency-Key} (the key the
 * connector built: {@code <paymentId>:authorize}, {@code <paymentId>:capture:...}); the PSP returns the first result
 * for a merchant account + key it already processed. JSON is snake_case, null fields omitted, unknown fields ignored.
 * <pre>
 * POST /authorizations                      {merchant_account, amount_minor, currency, payment_method_token,
 *                                            shopper_email, shopper_name, billing_country, merchant_order_ref}
 * POST /authorizations/{authorizationId}/captures  {merchant_account, amount_minor, currency}
 * POST /authorizations/{authorizationId}/cancels   {merchant_account}
 * POST /authorizations/{authorizationId}/refunds   {merchant_account, amount_minor, currency}
 * GET  /operations?merchant_account=..&amp;idempotency_key=..   (lookup, ADR-0004: scoped to the account)
 *
 * 2xx answer: {status: "approved" | "refused" | other (pending...), psp_reference, refusal_reason}
 * lookup 404 with body {status: "not_found"}: the PSP never processed that key on that account
 * </pre>
 *
 * <h2>Error mapping</h2>
 * Everything that is not a well-formed answer becomes status {@code "error"}, which the connector maps to
 * Unavailable (outcome unknown, the same key is replayed later, ADR-0003): 5xx, 429, read / connect timeout,
 * connection refused, a body stalling after the headers, any other exception of the call, unparseable or oversized
 * body, approved without a {@code psp_reference} matching {@code [A-Za-z0-9][A-Za-z0-9_.:-]{0,127}}, a lookup 404
 * without the {@code not_found} body (a wrong path or a proxy must never expire a real authorization), and any
 * other 3xx / 4xx, logged at WARN with the HTTP status only: a validation bug must never look like a card decline.
 * Unknown 2xx statuses (pending...) pass through: the connector maps them to Unavailable. Only 5xx, 429 and
 * timeouts / transport errors are flagged {@code pspDown} (counted by the circuit breaker): a 3xx / 4xx, a bad body
 * or a pending status can be provoked by one caller's own requests and must not cut the PSP off for everyone.
 *
 * <p>Logs carry the operation name, the HTTP status and exception class names only: never a body, a header value,
 * the API key, a URI (it holds the PSP reference) or an exception message.
 */
public class HttpSandboxPspApi implements SandboxPspApi, AutoCloseable {

    static final String API_KEY_HEADER = "X-Api-Key";
    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    /** Larger answers are not parsed: a PSP result is a few hundred bytes. */
    static final int MAX_RESPONSE_BYTES = 64 * 1024;
    /** Refusal reasons are stored as failure_code (VARCHAR(64)): anything else becomes {@link #UNSPECIFIED_REFUSAL}. */
    static final String UNSPECIFIED_REFUSAL = "psp_refused";
    private static final Pattern REFUSAL_REASON = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern PSP_REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");

    private static final Logger log = LoggerFactory.getLogger(HttpSandboxPspApi.class);

    /** Own mapper: the wire format must not change with the application's spring.jackson settings. */
    private static final JsonMapper WIRE = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(JsonInclude.Include.NON_NULL))
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final HttpClient httpClient;
    private final RestClient restClient;

    /**
     * @param apiKey kept only inside the RestClient default headers: no field, no toString
     */
    public HttpSandboxPspApi(URI baseUrl, Duration connectTimeout, Duration readTimeout, String apiKey) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        Objects.requireNonNull(apiKey, "apiKey");
        // Redirects are never followed (JDK default, stated here): a 3xx is an error, the key never leaves the host.
        // No proxy, whatever the JVM proxy properties say (-Dhttps.proxyHost...): an egress proxy would be explicit
        // config, not picked up by surprise.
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
                .defaultHeader(API_KEY_HEADER, apiKey)
                .build();
    }

    @Override
    public SandboxResult authorize(AuthorizeCall call) {
        var body = new AuthorizeRequest(call.merchantAccount(), call.amountMinor(), call.currency(),
                call.paymentMethodToken(), call.shopperEmail(), call.shopperName(), call.billingCountry(),
                call.merchantOrderRef());
        return post("authorize", call.idempotencyKey(), body, client -> client.post().uri("/authorizations"));
    }

    @Override
    public SandboxResult capture(String merchantAccount, String authorizationId, long amountMinor, String currency,
                                 String idempotencyKey) {
        return post("capture", idempotencyKey, new AmountRequest(merchantAccount, amountMinor, currency),
                client -> client.post().uri("/authorizations/{id}/captures", authorizationId));
    }

    @Override
    public SandboxResult cancel(String merchantAccount, String authorizationId, String idempotencyKey) {
        return post("cancel", idempotencyKey, new AccountRequest(merchantAccount),
                client -> client.post().uri("/authorizations/{id}/cancels", authorizationId));
    }

    @Override
    public SandboxResult refund(String merchantAccount, String authorizationId, long amountMinor, String currency,
                                String idempotencyKey) {
        return post("refund", idempotencyKey, new AmountRequest(merchantAccount, amountMinor, currency),
                client -> client.post().uri("/authorizations/{id}/refunds", authorizationId));
    }

    @Override
    public SandboxResult findOperation(String merchantAccount, String idempotencyKey) {
        RawResponse response;
        try {
            response = restClient.get()
                    .uri(uri -> uri.path("/operations")
                            .queryParam("merchant_account", "{account}")
                            .queryParam("idempotency_key", "{key}")
                            .build(merchantAccount, idempotencyKey))
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange((request, raw) -> RawResponse.read(raw.getStatusCode(), raw.getBody()));
        } catch (RuntimeException e) { // RestClientException, and anything the JDK client throws unwrapped
            return transportError("lookup", e);
        }
        if (response.status().value() == 404) {
            // Only an explicit "not_found" answer from the PSP: a bare 404 (wrong path, proxy) proves nothing.
            WireResult result = parse(response.body());
            if (result != null && "not_found".equals(result.status())) {
                return new SandboxResult("not_found", null, null);
            }
            log.warn("Sandbox PSP lookup answered HTTP 404 without a not_found result");
            return error("psp_bad_response");
        }
        SandboxResult result = toResult("lookup", response);
        if ("not_found".equals(result.status())) {
            // not_found is only trusted with its 404: a 2xx claiming it is an inconsistent answer.
            log.warn("Sandbox PSP lookup answered not_found with HTTP {}", response.status().value());
            return error("psp_bad_response");
        }
        return result;
    }

    @Override
    public void close() {
        httpClient.close();
    }

    private SandboxResult post(String operation, String idempotencyKey, Object body,
                               Function<RestClient, RestClient.RequestBodySpec> target) {
        byte[] json;
        try {
            json = WIRE.writeValueAsBytes(body);
        } catch (RuntimeException e) {
            log.warn("Sandbox PSP {} request not serializable: {}", operation, e.getClass().getSimpleName());
            return error("psp_request_error");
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
        return toResult(operation, response);
    }

    private static SandboxResult toResult(String operation, RawResponse response) {
        int status = response.status().value();
        if (response.status().is2xxSuccessful()) {
            WireResult result = parse(response.body());
            if (result == null || result.status() == null) {
                log.warn("Sandbox PSP {} answered HTTP {} with an unreadable body", operation, status);
                return error("psp_bad_response");
            }
            return switch (result.status()) {
                case "approved" -> validReference(result.pspReference())
                        ? new SandboxResult("approved", result.pspReference(), null)
                        : badApproval(operation);
                case "refused" -> new SandboxResult("refused", null, refusalReason(result.refusalReason()));
                // pending / processing / anything new: the connector maps it to Unavailable
                default -> new SandboxResult(result.status(), null, "psp_no_final_outcome");
            };
        }
        if (response.status().is5xxServerError() || status == 429) {
            log.warn("Sandbox PSP {} answered HTTP {}: outcome unknown", operation, status);
            return pspDown("psp_http_" + status);
        }
        // 3xx / other 4xx: our request is wrong (or the PSP contract changed). Never a decline.
        log.warn("Sandbox PSP {} rejected the request with HTTP {}", operation, status);
        return error("psp_http_" + status);
    }

    private static SandboxResult badApproval(String operation) {
        log.warn("Sandbox PSP {} approved without a valid psp_reference", operation);
        return error("psp_bad_response");
    }

    /**
     * Any failure of the call itself: outcome unknown. A body that breaks off after the headers (read-timeout reached
     * while reading it, or connection reset) counts as a timeout: the PSP received the request. Only an I/O failure
     * (timeout, refused or reset connection...) is a PSP fault; anything else thrown by the client (a header value it
     * rejects, a bug of ours) is our own problem and never counted against the PSP.
     */
    private static SandboxResult transportError(String operation, RuntimeException e) {
        boolean timeout = hasCause(e, HttpTimeoutException.class) || hasCause(e, BodyReadException.class);
        boolean io = timeout || hasCause(e, IOException.class);
        // Exception class names only: messages quote the URI, which holds the PSP reference.
        log.warn("Sandbox PSP {} failed: {} ({})", operation,
                timeout ? "timeout" : io ? "transport error" : "client error", rootCause(e).getClass().getSimpleName());
        if (!io) {
            return error("psp_client_error");
        }
        return pspDown(timeout ? "psp_timeout" : "psp_unreachable");
    }

    private static WireResult parse(byte[] body) {
        if (body == null || body.length == 0 || body.length > MAX_RESPONSE_BYTES) {
            return null;
        }
        try {
            return WIRE.readValue(body, WireResult.class);
        } catch (RuntimeException e) { // JacksonException: unchecked in Jackson 3; its message quotes the body
            return null;
        }
    }

    /** Same allow-list as the domain {@code PspReference}: PSP-controlled bytes are stored and shown to merchants. */
    private static boolean validReference(String reference) {
        return reference != null && PSP_REFERENCE.matcher(reference).matches();
    }

    private static String refusalReason(String reason) {
        return reason != null && REFUSAL_REASON.matcher(reason).matches() ? reason : UNSPECIFIED_REFUSAL;
    }

    /** Our request or the answer is the problem (3xx / 4xx, unreadable body...): never counted against the PSP. */
    private static SandboxResult error(String reason) {
        return new SandboxResult("error", null, reason, false);
    }

    /** The PSP is down or overloaded (5xx, 429, timeout, transport): counted by the circuit breaker. */
    private static SandboxResult pspDown(String reason) {
        return new SandboxResult("error", null, reason, true);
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

    record AuthorizeRequest(String merchantAccount, long amountMinor, String currency, String paymentMethodToken,
                            String shopperEmail, String shopperName, String billingCountry, String merchantOrderRef) {
        @Override
        public String toString() {
            return "AuthorizeRequest[merchantAccount=" + merchantAccount + ", shopper=REDACTED]";
        }
    }

    record AmountRequest(String merchantAccount, long amountMinor, String currency) {
    }

    record AccountRequest(String merchantAccount) {
    }

    record WireResult(String status, String pspReference, String refusalReason) {
    }
}
