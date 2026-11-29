package com.alexis.payment.adapter.out.psp.acquirerb;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The fictional acquirer behind the wire format of {@link AcquirerBHttpClient}, on the JDK's HttpServer. Written
 * independently of the client (its own signature check, its own JSON), so a bug in the client's canonical string
 * fails the tests instead of being mirrored here.
 *
 * <p>Behaviour: every request must carry a valid HMAC-SHA256 signature over timestamp + method + raw path and query +
 * Idempotency-Key (empty line when absent) + body, compared in constant time, with a timestamp within 5 minutes (else 401). POSTs are memoized by account +
 * Idempotency-Key and a replay returns the CURRENT state of the resource (a {@code received} refund settled since then
 * comes back {@code succeeded}). Payments and operations are kept for good and searchable, scoped to the account.
 * Money moves (refunded total) are only counted when an operation succeeds, once.
 *
 * <p>Tokens: {@value #REFUSED_TOKEN} refused (code 101), {@value #RECEIVED_TOKEN} received, anything else authorized.
 */
public final class AcquirerBHttpStub implements AutoCloseable {

    public static final String REFUSED_TOKEN = "tok_acqb_refused";
    public static final String RECEIVED_TOKEN = "tok_acqb_received";
    static final Duration MAX_SKEW = Duration.ofMinutes(5);

    /** Header names in lower case; path and query raw (as signed). */
    public record Recorded(String method, String rawPath, String rawQuery, Map<String, String> headers, String body) {
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /** One payment or operation, mutable status ({@code received} settles later). */
    private static final class Resource {
        final String id;
        final String account;
        final String merchantReference;
        final String type;
        final String idempotencyKey;
        final long amountMinor;
        volatile String status;
        volatile Integer refusalCode;
        final List<Resource> operations = new CopyOnWriteArrayList<>();

        Resource(String id, String account, String merchantReference, String type, String idempotencyKey,
                 long amountMinor, String status, Integer refusalCode) {
            this.id = id;
            this.account = account;
            this.merchantReference = merchantReference;
            this.type = type;
            this.idempotencyKey = idempotencyKey;
            this.amountMinor = amountMinor;
            this.status = status;
            this.refusalCode = refusalCode;
        }
    }

    private static final Pattern FOLLOW_UP = Pattern.compile("/v2/payments/([^/]+)/(captures|reversals|refunds)");
    private static final Pattern OPERATIONS = Pattern.compile("/v2/payments/([^/]+)/operations");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final byte[] secret;
    private final Map<String, Resource> byIdempotency = new ConcurrentHashMap<>();
    private final Map<String, Resource> paymentsById = new ConcurrentHashMap<>();
    private final Map<String, Long> refundedMinorByPayment = new ConcurrentHashMap<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger rejectedSignatures = new AtomicInteger();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile Integer forcedStatus;
    private volatile String forcedBody;
    private volatile Duration delayAfterProcessing = Duration.ZERO;
    private volatile Duration bodyStall = Duration.ZERO;
    private volatile boolean refundsReceived;
    private volatile boolean capturesReceived;
    private volatile boolean ignoreSearchFilter;
    private volatile Integer operationsSearchStatus;
    private volatile String operationsSearchBody;

    public AcquirerBHttpStub(String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<Recorded> requests() {
        return Collections.unmodifiableList(requests);
    }

    public int rejectedSignatures() {
        return rejectedSignatures.get();
    }

    /** What the acquirer actually paid back on a payment (succeeded refunds only). */
    public long refundedMinor(String pspPaymentId) {
        return refundedMinorByPayment.getOrDefault(pspPaymentId, 0L);
    }

    /** New refunds are accepted as {@code received} (asynchronous), until {@link #settleReceived()}. */
    public void answerRefundsReceived(boolean received) {
        this.refundsReceived = received;
    }

    public void answerCapturesReceived(boolean received) {
        this.capturesReceived = received;
    }

    /** Every {@code received} operation succeeds now (and refunded money is counted, once). */
    public void settleReceived() {
        for (Resource payment : paymentsById.values()) {
            for (Resource operation : payment.operations) {
                if ("received".equals(operation.status)) {
                    succeed(payment, operation);
                }
            }
        }
    }

    /** A misbehaving acquirer: the payment search answers another payment of the account, whatever was asked. */
    public void ignoreSearchFilter(boolean ignore) {
        this.ignoreSearchFilter = ignore;
    }

    /**
     * Only {@code GET /v2/payments/{id}/operations} gets this answer (signature still checked); the payment search and
     * the POSTs work as usual. {@code null} status: back to normal.
     */
    public void answerOperationsSearchWith(Integer status, String body) {
        this.operationsSearchBody = body;
        this.operationsSearchStatus = status;
    }

    /** Every next request gets this answer, without being processed. {@code null} body: empty body. */
    public void respondWith(int status, String body) {
        this.forcedBody = body;
        this.forcedStatus = status;
    }

    /** Requests are processed (and memoized), then answered after {@code delay}. */
    public void delayAfterProcessing(Duration delay) {
        this.delayAfterProcessing = delay;
    }

    /** Answers send the headers and half the body, then stall for {@code stall} before the rest. */
    public void stallBodyAfterHeaders(Duration stall) {
        this.bodyStall = stall;
    }

    public void reset() {
        bodyStall = Duration.ZERO;
        forcedStatus = null;
        forcedBody = null;
        delayAfterProcessing = Duration.ZERO;
        refundsReceived = false;
        capturesReceived = false;
        ignoreSearchFilter = false;
        operationsSearchStatus = null;
        operationsSearchBody = null;
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            String body = new String(rawBody, StandardCharsets.UTF_8);
            Map<String, String> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
            String method = exchange.getRequestMethod();
            String rawPath = exchange.getRequestURI().getRawPath();
            String rawQuery = exchange.getRequestURI().getRawQuery();
            requests.add(new Recorded(method, rawPath, rawQuery, Map.copyOf(headers), body));

            if (forcedStatus != null) {
                write(exchange, forcedStatus, forcedBody);
                return;
            }
            if (!validSignature(method, rawPath, rawQuery, headers, rawBody)) {
                rejectedSignatures.incrementAndGet();
                write(exchange, 401, "{\"error\":\"invalid_signature\"}");
                return;
            }
            Answer answer = process(method, decode(rawPath), queryParams(rawQuery), headers.get("idempotency-key"),
                    body);
            Duration delay = delayAfterProcessing;
            if (!delay.isZero()) {
                Thread.sleep(delay);
            }
            write(exchange, answer.status(), answer.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // The client gave up (read timeout): nothing to answer to.
        }
    }

    private boolean validSignature(String method, String rawPath, String rawQuery, Map<String, String> headers,
                                   byte[] body) {
        String timestamp = headers.get("x-acqb-timestamp");
        String signature = headers.get("x-acqb-signature");
        if (timestamp == null || signature == null || !signature.startsWith("v1=")) {
            return false;
        }
        try {
            Instant signedAt = Instant.ofEpochSecond(Long.parseLong(timestamp));
            if (Duration.between(signedAt, Instant.now()).abs().compareTo(MAX_SKEW) > 0) {
                return false;
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String target = rawQuery == null ? rawPath : rawPath + "?" + rawQuery;
            String key = headers.getOrDefault("idempotency-key", "");
            mac.update(String.join("\n", timestamp, method, target, key, "").getBytes(StandardCharsets.UTF_8));
            byte[] expected = mac.doFinal(body);
            byte[] given = HexFormat.of().parseHex(signature.substring(3));
            return MessageDigest.isEqual(expected, given); // constant time
        } catch (NumberFormatException | GeneralSecurityException e) {
            return false;
        } catch (IllegalArgumentException e) { // not hex
            return false;
        }
    }

    private record Answer(int status, String body) {
    }

    private Answer process(String method, String path, Map<String, String> query, String key, String body) {
        if ("GET".equals(method)) {
            String account = query.get("account");
            if ("/v2/payments".equals(path)) {
                String reference = query.get("merchant_reference");
                List<Resource> found = paymentsById.values().stream()
                        .filter(p -> p.account.equals(account))
                        .filter(p -> ignoreSearchFilter != p.merchantReference.equals(reference))
                        .limit(ignoreSearchFilter ? 1 : Long.MAX_VALUE)
                        .toList();
                return list(found);
            }
            Matcher operations = OPERATIONS.matcher(path);
            if (operations.matches() && operationsSearchStatus != null) {
                return new Answer(operationsSearchStatus, operationsSearchBody);
            }
            if (operations.matches()) {
                Resource payment = paymentsById.get(operations.group(1));
                if (payment == null || !payment.account.equals(account)) {
                    return new Answer(404, "{\"error\":\"no_such_payment\"}");
                }
                String wanted = query.get("idempotency_key");
                return list(payment.operations.stream().filter(o -> o.idempotencyKey.equals(wanted)).toList());
            }
            return new Answer(404, "{\"error\":\"no_route\"}");
        }
        if (!"POST".equals(method) || key == null) {
            return new Answer(400, "{\"error\":\"bad_request\"}");
        }
        JsonNode json = JSON.readTree(body);
        String account = json.path("account").asString();
        if ("/v2/payments".equals(path)) {
            Resource payment = byIdempotency.computeIfAbsent(account + "|" + key, k -> {
                String token = json.path("payment_method").path("token").asString();
                String status = switch (token) {
                    case REFUSED_TOKEN -> "refused";
                    case RECEIVED_TOKEN -> "received";
                    default -> "authorized";
                };
                Resource created = new Resource("pay_" + UUID.randomUUID().toString().replace("-", ""), account,
                        json.path("merchant_reference").asString(), "payment", key,
                        json.path("amount").path("value").asLong(), status, "refused".equals(status) ? 101 : null);
                paymentsById.put(created.id, created);
                return created;
            });
            return resource(payment, 201);
        }
        Matcher followUp = FOLLOW_UP.matcher(path);
        if (followUp.matches()) {
            Resource payment = paymentsById.get(followUp.group(1));
            if (payment == null || !payment.account.equals(account)) {
                return new Answer(404, "{\"error\":\"no_such_payment\"}");
            }
            String type = followUp.group(2);
            long amount = json.path("amount").path("value").asLong();
            Resource operation = byIdempotency.computeIfAbsent(account + "|" + key, k -> {
                boolean async = ("refunds".equals(type) && refundsReceived)
                        || ("captures".equals(type) && capturesReceived);
                Resource created = new Resource("op_" + UUID.randomUUID().toString().replace("-", ""), account,
                        payment.merchantReference, type, key, amount, "received", null);
                payment.operations.add(created);
                if (!async) {
                    succeed(payment, created);
                }
                return created;
            });
            return resource(operation, 201);
        }
        return new Answer(404, "{\"error\":\"no_route\"}");
    }

    private synchronized void succeed(Resource payment, Resource operation) {
        if (!"received".equals(operation.status)) {
            return;
        }
        operation.status = "succeeded";
        if ("refunds".equals(operation.type)) {
            refundedMinorByPayment.merge(payment.id, operation.amountMinor, Long::sum);
        }
    }

    private static Answer resource(Resource resource, int status) {
        return new Answer(status, JSON.writeValueAsString(toJson(resource)));
    }

    private static Answer list(List<Resource> resources) {
        List<Map<String, Object>> data = new ArrayList<>();
        resources.forEach(r -> data.add(toJson(r)));
        return new Answer(200, JSON.writeValueAsString(Map.of("data", data)));
    }

    private static Map<String, Object> toJson(Resource resource) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", resource.id);
        json.put("type", resource.type);
        json.put("merchant_reference", resource.merchantReference);
        json.put("idempotency_key", resource.idempotencyKey);
        json.put("status", resource.status);
        if (resource.refusalCode != null) {
            json.put("refusal_code", resource.refusalCode);
        }
        return json;
    }

    private static String decode(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static Map<String, String> queryParams(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return params;
    }

    private void write(HttpExchange exchange, int status, String body) throws IOException, InterruptedException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            Duration stall = bodyStall;
            if (stall.isZero() || bytes.length < 2) {
                out.write(bytes);
                return;
            }
            out.write(bytes, 0, bytes.length / 2);
            out.flush();
            Thread.sleep(stall);
            out.write(bytes, bytes.length / 2, bytes.length - bytes.length / 2);
        }
    }
}
