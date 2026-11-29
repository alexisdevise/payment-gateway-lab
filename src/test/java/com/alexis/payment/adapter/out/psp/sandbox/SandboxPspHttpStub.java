package com.alexis.payment.adapter.out.psp.sandbox;

import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspApi.AuthorizeCall;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspApi.SandboxResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The sandbox PSP behind the wire format of {@link HttpSandboxPspApi}, on the JDK's HttpServer (no WireMock). Its
 * business behaviour is {@link SimulatedSandboxPspApi}: de-duplication per merchant account + Idempotency-Key, lookup
 * scoped to the account. Records every request, can force an answer, and can answer late AFTER processing the call
 * (a read timeout whose outcome is unknown to the client).
 */
public final class SandboxPspHttpStub implements AutoCloseable {

    /** Header names in lower case. */
    public record Recorded(String method, String path, String query, Map<String, String> headers, String body) {
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private static final Pattern FOLLOW_UP = Pattern.compile("/authorizations/([^/]+)/(captures|cancels|refunds)");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String apiKey;
    private final SimulatedSandboxPspApi psp = new SimulatedSandboxPspApi();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile Integer forcedStatus;
    private volatile String forcedBody;
    private volatile Duration delayAfterProcessing = Duration.ZERO;
    private volatile Duration bodyStall = Duration.ZERO;

    public SandboxPspHttpStub(String apiKey) {
        this.apiKey = apiKey;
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

    public SimulatedSandboxPspApi simulated() {
        return psp;
    }

    public List<Recorded> requests() {
        return Collections.unmodifiableList(requests);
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
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            requests.add(new Recorded(exchange.getRequestMethod(), path, query, Map.copyOf(headers), body));

            if (forcedStatus != null) {
                write(exchange, forcedStatus, forcedBody);
                return;
            }
            if (!apiKey.equals(headers.get("x-api-key"))) {
                write(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            Answer answer = process(exchange.getRequestMethod(), path, query, headers.get("idempotency-key"), body);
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

    private record Answer(int status, String body) {
    }

    private Answer process(String method, String path, String query, String key, String body) {
        if ("GET".equals(method) && "/operations".equals(path)) {
            Map<String, String> params = queryParams(query);
            SandboxResult found = psp.findOperation(params.get("merchant_account"), params.get("idempotency_key"));
            return "not_found".equals(found.status()) ? new Answer(404, "{\"status\":\"not_found\"}") : toAnswer(found);
        }
        if (!"POST".equals(method) || key == null) {
            return new Answer(400, "{\"error\":\"bad_request\"}");
        }
        JsonNode json = JSON.readTree(body);
        String account = json.path("merchant_account").asString();
        if ("/authorizations".equals(path)) {
            return toAnswer(psp.authorize(new AuthorizeCall(account, json.path("amount_minor").asLong(),
                    json.path("currency").asString(), json.path("payment_method_token").asString(),
                    text(json, "shopper_email"), text(json, "shopper_name"), text(json, "billing_country"),
                    text(json, "merchant_order_ref"), key)));
        }
        Matcher followUp = FOLLOW_UP.matcher(path);
        if (followUp.matches()) {
            String authorization = followUp.group(1);
            long amount = json.path("amount_minor").asLong();
            String currency = text(json, "currency");
            return toAnswer(switch (followUp.group(2)) {
                case "captures" -> psp.capture(account, authorization, amount, currency, key);
                case "cancels" -> psp.cancel(account, authorization, key);
                default -> psp.refund(account, authorization, amount, currency, key);
            });
        }
        return new Answer(404, "{\"error\":\"no_route\"}");
    }

    private static Answer toAnswer(SandboxResult result) {
        Map<String, String> json = new LinkedHashMap<>();
        json.put("status", result.status());
        if (result.pspReference() != null) {
            json.put("psp_reference", result.pspReference());
        }
        if (result.refusalReason() != null) {
            json.put("refusal_reason", result.refusalReason());
        }
        return new Answer("error".equals(result.status()) ? 503 : 200, JSON.writeValueAsString(json));
    }

    private static String text(JsonNode json, String field) {
        JsonNode value = json.get(field);
        return value == null || value.isNull() ? null : value.asString();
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
