package com.alexis.payment;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletResponse;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Security filter chains (config.ApiSecurityConfiguration) end to end, through HTTP and a real PostgreSQL:
 * every endpoint x every kind of caller (BOLA / channel matrix), the deny-by-default chains, the management port, and
 * what must NOT be there (generated password, session cookie). Its own consumers: one ECOMMERCE and one MERCHANT_BO
 * consumer per merchant, so that "another merchant's key" exists on both channels.
 *
 * <p>Class-level output capture, declared before the Spring extension: the startup log of this test's own context
 * (its own PostgreSQL container, so never a cached one) is part of {@link CapturedOutput}.
 */
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
@ActiveProfiles("local")
@AutoConfigureRestTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "PAYMENT_CRYPTO_KEY_DEV=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        "payment.reconciliation.enabled=false",
        // Webhooks of acquirer_b on (its API is never called here: nothing routes to it).
        "payment.psp.acquirer-b.enabled=true",
        "payment.psp.acquirer-b.base-url=http://127.0.0.1:9",
        "payment.psp.acquirer-b.webhook.enabled=true"})
class ApiSecurityIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String CHECKOUT_KEY = "dev-ecommerce-key-local";
    private static final String OTHER_CHECKOUT_KEY = "dev-other-checkout-key-change-me";
    private static final String MERCHANT_KEY = "dev-merchant-bo-key-change-me";
    private static final String OTHER_MERCHANT_KEY = "dev-other-merchant-key-change-me";

    private static final String SIGNING_SECRET = "it-acquirer-b-signing-secret-7c1e5a9d3f";
    private static final String WEBHOOK_SECRET = "it-acquirer-b-webhook-secret-4b8e2f6a1c";
    private static final String WEBHOOK_PATH = "/api/v1/psp/acquirer_b/webhooks";

    /** The consumers of this test replace those of application-local.yml (a list is bound from one source only). */
    @DynamicPropertySource
    static void consumers(DynamicPropertyRegistry registry) {
        registry.add("payment.psp.acquirer-b.signing-secret-file", () -> secretFile(SIGNING_SECRET));
        registry.add("payment.psp.acquirer-b.webhook.secret-file", () -> secretFile(WEBHOOK_SECRET));
        String[][] consumers = {
                {"checkout-web", "ECOMMERCE", "merchant-demo", CHECKOUT_KEY},
                {"checkout-other", "ECOMMERCE", "merchant-other", OTHER_CHECKOUT_KEY},
                {"merchant-backoffice", "MERCHANT_BO", "merchant-demo", MERCHANT_KEY},
                {"other-merchant-backoffice", "MERCHANT_BO", "merchant-other", OTHER_MERCHANT_KEY}};
        for (int i = 0; i < consumers.length; i++) {
            String[] c = consumers[i];
            String prefix = "payment.consumers[" + i + "].";
            registry.add(prefix + "id", () -> c[0]);
            registry.add(prefix + "channel", () -> c[1]);
            registry.add(prefix + "merchant-id", () -> c[2]);
            registry.add(prefix + "api-key-sha256", () -> sha256(c[3]));
        }
    }

    @Autowired
    RestTestClient http;
    @Autowired
    AesGcmPayloadCipher cipher;
    @Autowired
    ApplicationContext context;
    @Autowired
    JdbcTemplate jdbc;
    @LocalManagementPort
    int managementPort;
    @LocalServerPort
    int serverPort;

    // ------------------------------------------------------------------ BOLA / channel matrix

    enum Endpoint {
        CHECKOUT_AUTHORIZE(Channel.ECOMMERCE, false),
        CHECKOUT_GET(Channel.ECOMMERCE, false),
        MERCHANT_CAPTURE(Channel.MERCHANT_BO, true),
        MERCHANT_VOID(Channel.MERCHANT_BO, true),
        MERCHANT_REFUND(Channel.MERCHANT_BO, true),
        MERCHANT_GET(Channel.MERCHANT_BO, false);

        final Channel channel;
        final boolean mutates;

        Endpoint(Channel channel, boolean mutates) {
            this.channel = channel;
            this.mutates = mutates;
        }
    }

    enum Channel { ECOMMERCE, MERCHANT_BO }

    enum Caller { NO_KEY, INVALID_KEY, OTHER_CHANNEL, OTHER_MERCHANT, OWNER }

    static Stream<Arguments> everyEndpointTimesEveryCaller() {
        return Arrays.stream(Endpoint.values())
                .flatMap(e -> Arrays.stream(Caller.values()).map(c -> Arguments.of(e, c)));
    }

    @ParameterizedTest(name = "{0} as {1}")
    @MethodSource("everyEndpointTimesEveryCaller")
    void every_endpoint_answers_each_kind_of_caller_as_expected(Endpoint endpoint, Caller caller) {
        // The victim: a payment of merchant-demo, captured first when the endpoint needs it.
        String victimKey = newKey();
        String id = authorize(CHECKOUT_KEY, victimKey).getResponseBody().get("payment_id").asString();
        if (endpoint == Endpoint.MERCHANT_REFUND) {
            assertThat(call(Endpoint.MERCHANT_CAPTURE, MERCHANT_KEY, id, null).getStatus().value()).isEqualTo(200);
        }
        String statusBefore = ownerView(id);

        String apiKey = keyOf(endpoint.channel, caller);
        // Authorize: the other merchant replays the victim's Idempotency-Key, the owner sends a fresh one.
        String idempotencyKey = endpoint == Endpoint.CHECKOUT_AUTHORIZE && caller != Caller.OWNER ? victimKey : newKey();
        EntityExchangeResult<JsonNode> result = call(endpoint, apiKey, id, idempotencyKey);
        int status = result.getStatus().value();
        JsonNode body = result.getResponseBody();
        HttpHeaders headers = result.getResponseHeaders();

        switch (caller) {
            case NO_KEY, INVALID_KEY -> {
                assertThat(status).isEqualTo(401);
                assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
                assertThat(body.get("code").asString()).isEqualTo("unauthenticated");
                assertThat(body.get("type").asString()).isEqualTo("urn:payment-gateway:problem:unauthenticated");
                assertThat(headers.getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("ApiKey ");
            }
            case OTHER_CHANNEL -> {
                assertThat(status).isEqualTo(403);
                assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
                assertThat(body.get("code").asString()).isEqualTo("wrong_channel");
            }
            case OTHER_MERCHANT -> {
                if (endpoint == Endpoint.CHECKOUT_AUTHORIZE) {
                    // Idempotency keys are scoped per merchant: a new payment of merchant-other, never a replay.
                    assertThat(status).isEqualTo(201);
                    assertThat(headers.getFirst("Idempotent-Replayed")).isEqualTo("false");
                    assertThat(body.get("payment_id").asString()).isNotEqualTo(id);
                } else {
                    // 404, not 403: no existence oracle.
                    assertThat(status).isEqualTo(404);
                    assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
                    assertThat(body.get("code").asString()).isEqualTo("payment_not_found");
                }
            }
            case OWNER -> {
                assertThat(status).isBetween(200, 299);
                assertThat(body.get("payment_id").asString()).isNotBlank();
                if (endpoint != Endpoint.CHECKOUT_AUTHORIZE) {
                    assertThat(body.get("payment_id").asString()).isEqualTo(id);
                }
            }
        }
        assertThat(headers.get(HttpHeaders.SET_COOKIE)).as("stateless: no session cookie").isNull();
        if (endpoint.mutates && caller != Caller.OWNER) {
            assertThat(ownerView(id)).as("refused calls change nothing").isEqualTo(statusBefore);
        }
        if (endpoint.mutates && caller == Caller.OWNER) {
            assertThat(ownerView(id)).isNotEqualTo(statusBefore);
        }
    }

    // ------------------------------------------------------------------ PSP webhooks (docs/adr/0008)

    /** API keys open nothing on the webhook path: the PSP authenticates with a signature only. */
    @ParameterizedTest
    @ValueSource(strings = {CHECKOUT_KEY, MERCHANT_KEY, OTHER_CHECKOUT_KEY, OTHER_MERCHANT_KEY, "invalid-key"})
    void consumer_api_keys_are_not_accepted_on_the_webhook_path(String apiKey) throws Exception {
        HttpResponse<String> response = rawPost(WEBHOOK_PATH, Map.of("X-Api-Key", apiKey), webhookBody());

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"unauthenticated\"");
        assertThat(response.headers().firstValue(HttpHeaders.WWW_AUTHENTICATE)).hasValueSatisfying(
                v -> assertThat(v).startsWith("PspSignature "));
    }

    /** A valid webhook signature authenticates nothing but the webhook endpoint of its own PSP. */
    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/checkout/payments", "/api/v1/merchant/payments/%s/capture",
            "/api/v1/merchant/payments/%s/refund", "/api/v1/other"})
    void a_valid_webhook_signature_opens_no_consumer_endpoint(String template) throws Exception {
        String id = authorize(CHECKOUT_KEY, newKey()).getResponseBody().get("payment_id").asString();
        String statusBefore = ownerView(id);
        String body = webhookBody();

        HttpResponse<String> response = rawPost(template.formatted(id),
                Map.of("X-AcqB-Webhook-Signature", webhookSignature(body), "Idempotency-Key", newKey()), body);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"unauthenticated\"");
        assertThat(ownerView(id)).isEqualTo(statusBefore);
    }

    @Test
    void the_webhook_endpoint_answers_its_signed_psp_and_nobody_else() throws Exception {
        String body = webhookBody();
        HttpResponse<String> signed = rawPost(WEBHOOK_PATH,
                Map.of("X-AcqB-Webhook-Signature", webhookSignature(body)), body);
        assertThat(signed.statusCode()).as("an event about no payment: processed, ignored").isEqualTo(200);
        assertThat(signed.headers().firstValue(HttpHeaders.SET_COOKIE)).isEmpty();

        // Not a POST, with a key or not: unauthenticated.
        assertThat(get(WEBHOOK_PATH, CHECKOUT_KEY).getStatus().value()).isEqualTo(401);
        // A PSP without enabled webhooks, or no PSP at all: the deny-by-default 404, whoever asks.
        for (String path : new String[]{"/api/v1/psp/SANDBOX/webhooks", "/api/v1/psp/unknown/webhooks"}) {
            for (String key : new String[]{null, CHECKOUT_KEY, MERCHANT_KEY}) {
                HttpResponse<String> response = rawPost(path, key == null ? Map.of()
                        : Map.of("X-Api-Key", key, "X-AcqB-Webhook-Signature", webhookSignature(body)), body);
                assertThat(response.statusCode()).as(path).isEqualTo(404);
                assertThat(response.body()).contains("\"code\":\"not_found\"");
            }
        }
        // Next to the webhook path: still the "other /api/**" chain.
        assertThat(get("/api/v1/psp/acquirer_b/webhooks/x", MERCHANT_KEY).getStatus().value()).isEqualTo(403);
    }

    /**
     * Other spellings of the webhook path: none may reach the handler, whatever the signature. Statuses as the chains
     * stand: trailing slash and the lower-case PSP code variants fall to other chains or to the canonical-URI check.
     */
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "/api/v1/psp/acquirer_b/webhooks/      | 401",   // not the webhook pattern: "other /api/**", no key
            "/API/v1/psp/acquirer_b/webhooks       | 404",   // case-sensitive: deny by default
            "/api/v1/psp/ACQUIRER_B/webhooks       | 404",   // no such PSP code
            "/api/v1/psp/acquirer%5Fb/webhooks     | 404",   // encoded spelling of an enabled code: refused
            "/api/v1/psp/acquirer_b;x=1/webhooks   | 400",   // firewall: matrix parameter
            "/api/v1/psp/acquirer_b%2Fwebhooks     | 400",   // firewall: encoded slash
            "/api/v1/psp/acquirer_b/webhooks;x=1   | 400"})
    void other_spellings_of_the_webhook_path_never_reach_the_handler(String path, int expected) throws Exception {
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "");
        String body = webhookBody().replaceFirst("\"event_id\":\"[^\"]+\"", "\"event_id\":\"" + eventId + "\"");

        HttpResponse<String> response = rawPost(path, Map.of("X-AcqB-Webhook-Signature", webhookSignature(body)),
                body);

        assertThat(response.statusCode()).isEqualTo(expected);
        assertThat(jdbc.queryForObject("select count(*) from psp_webhook_event where event_id = ?", Integer.class,
                eventId)).as("the use case never saw it").isZero();
    }

    // ------------------------------------------------------------------ deny by default

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/other", "/api/v2/checkout/payments", "/api/v1/checkoutx/payments"})
    void api_paths_outside_both_channels_are_refused_to_every_consumer(String path) {
        assertThat(get(path, null).getStatus().value()).isEqualTo(401);
        for (String key : new String[]{CHECKOUT_KEY, MERCHANT_KEY}) {
            EntityExchangeResult<JsonNode> result = get(path, key);
            assertThat(result.getStatus().value()).isEqualTo(403);
            assertThat(result.getResponseBody().get("code").asString()).isEqualTo("wrong_channel");
        }
    }

    @Test
    void paths_outside_the_api_are_not_found_whoever_asks() throws Exception {
        for (String key : new String[]{null, CHECKOUT_KEY, "wrong-key"}) {
            // /error: only an ERROR dispatch may reach it; /API/...: matching is case-sensitive, like Spring MVC.
            for (String path : new String[]{"/", "/actuator/health", "/actuator/prometheus", "/index.html", "/error",
                    "/API/v1/checkout/payments", "/Api/v1/merchant/payments/" + UUID.randomUUID()}) {
                EntityExchangeResult<JsonNode> result = get(path, key);
                assertThat(result.getStatus().value()).as(path).isEqualTo(404);
                assertThat(result.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
                assertThat(result.getResponseBody().get("code").asString()).isEqualTo("not_found");
            }
        }
        // No handler, status 404: Spring Web's convention tags it NOT_FOUND (401 / 403 stay UNKNOWN).
        List<String> notFound = management("/actuator/prometheus").body().lines()
                .filter(l -> l.startsWith("http_server_requests_seconds_count{") && l.contains("status=\"404\""))
                .toList();
        assertThat(notFound).anySatisfy(l -> assertThat(l).contains("uri=\"NOT_FOUND\""))
                .noneSatisfy(l -> assertThat(l).contains("uri=\"UNKNOWN\""));
    }

    @Test
    void a_url_refused_by_the_firewall_is_a_problem_detail_400() {
        EntityExchangeResult<JsonNode> result = get("/api/v1/merchant/payments/" + UUID.randomUUID()
                + ";jsessionid=x", MERCHANT_KEY);

        assertThat(result.getStatus().value()).isEqualTo(400);
        assertThat(result.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(result.getResponseBody().get("code").asString()).isEqualTo("invalid_request");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/merchant/payments/%2F..%2Fx", "/api/v1/merchant//payments/x",
            "//api/v1/merchant/payments/x", "/api/v1/merchant/payments/%2e%2e/x", "/api/v1/checkout/payments/%5Cx"})
    void encoded_separators_and_empty_segments_are_refused_with_400(String rawPath) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + serverPort + rawPath))
                .header("X-Api-Key", MERCHANT_KEY).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(400);
    }

    /**
     * An error raised behind an API chain is rendered by an ERROR dispatch to /error, which only the deny-by-default
     * chain matches: its ERROR dispatch permit keeps the original status (here 500, not a 404 not_found).
     */
    @Test
    void an_error_dispatch_behind_an_api_chain_keeps_its_status() {
        EntityExchangeResult<JsonNode> result = get(ErrorDispatchProbe.PATH, CHECKOUT_KEY);

        assertThat(result.getStatus().value()).isEqualTo(500);
        assertThat(result.getResponseBody().path("code").asString("")).isNotEqualTo("not_found");
        assertThat(result.getResponseBody().path("status").asInt()).isEqualTo(500);
        assertThat(get(ErrorDispatchProbe.PATH, null).getStatus().value()).as("still behind the chain").isEqualTo(401);
    }

    /** Test-only endpoint inside the ECOMMERCE URL space, answering with a container error (sendError). */
    @TestConfiguration
    @Import(ErrorDispatchProbe.class)
    static class ErrorDispatchProbeConfiguration {
    }

    @RestController
    static class ErrorDispatchProbe {
        static final String PATH = "/api/v1/checkout/test-only/send-error";

        @GetMapping(PATH)
        void sendError(HttpServletResponse response) throws IOException {
            response.sendError(500);
        }
    }

    // ------------------------------------------------------------------ local profile: browser demo pages

    @Test
    void local_cors_answers_the_preflight_and_decorates_the_401() throws Exception {
        HttpRequest preflight = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort
                        + "/api/v1/checkout/payments"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "http://localhost:5500")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "x-api-key,idempotency-key,content-type")
                .build();
        HttpResponse<String> answer = HttpClient.newHttpClient().send(preflight, HttpResponse.BodyHandlers.ofString());

        assertThat(answer.statusCode()).as("no X-Api-Key on a preflight, answered before the chains").isEqualTo(200);
        assertThat(answer.headers().firstValue("Access-Control-Allow-Origin")).hasValue("http://localhost:5500");

        HttpResponse<String> rejected = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + serverPort + "/api/v1/checkout/payments/" + UUID.randomUUID()))
                .header("Origin", "http://localhost:5500").build(), HttpResponse.BodyHandlers.ofString());
        assertThat(rejected.statusCode()).isEqualTo(401);
        assertThat(rejected.headers().firstValue("Access-Control-Allow-Origin")).as("the page can read the problem")
                .hasValue("http://localhost:5500");
    }

    // ------------------------------------------------------------------ management port

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness",
            "/actuator/info", "/actuator/prometheus", "/actuator/metrics"})
    void open_actuator_endpoints_need_no_key_on_the_management_port(String path) throws Exception {
        HttpResponse<String> response = management(path);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue(HttpHeaders.SET_COOKIE)).isEmpty();
        assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator", "/actuator/", "/actuator/env", "/actuator/beans", "/actuator/heapdump",
            "/actuator/loggers", "/"})
    void anything_else_on_the_management_port_is_not_found(String path) throws Exception {
        HttpResponse<String> response = management(path);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("\"code\":\"not_found\"");
    }

    @Test
    void the_api_chains_still_apply_on_the_management_port() throws Exception {
        assertThat(management("/api/v1/checkout/payments/" + UUID.randomUUID()).statusCode()).isEqualTo(401);
    }

    // ------------------------------------------------------------------ what must not be there

    @Test
    void no_default_user_nor_generated_password(CapturedOutput output) {
        assertThat(output.getOut()).as("startup log captured").contains("Started ApiSecurityIntegrationTest");
        assertThat(output.getOut()).doesNotContainIgnoringCase("generated security password");
        assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
    }

    @Test
    void responses_carry_security_headers_and_no_session_cookie() {
        EntityExchangeResult<JsonNode> created = authorize(CHECKOUT_KEY, newKey());
        EntityExchangeResult<JsonNode> unauthorized = get("/api/v1/checkout/payments/" + UUID.randomUUID(), null);
        EntityExchangeResult<JsonNode> forbidden = get("/api/v1/checkout/payments/" + UUID.randomUUID(), MERCHANT_KEY);

        assertThat(created.getStatus().value()).isEqualTo(201);
        assertThat(unauthorized.getStatus().value()).isEqualTo(401);
        assertThat(forbidden.getStatus().value()).isEqualTo(403);
        for (EntityExchangeResult<JsonNode> r : List.of(created, unauthorized, forbidden)) {
            HttpHeaders h = r.getResponseHeaders();
            assertThat(h.get(HttpHeaders.SET_COOKIE)).isNull();
            assertThat(h.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(h.getFirst("X-Frame-Options")).isEqualTo("DENY");
            assertThat(h.getFirst(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        }
    }

    @Test
    void rejections_are_logged_with_their_reason_and_never_the_key(CapturedOutput output) {
        String wrongKey = "wrong-key-" + UUID.randomUUID();
        String path = "/api/v1/merchant/payments/" + UUID.randomUUID();
        get(path, null);
        get(path, wrongKey);
        get(path, CHECKOUT_KEY);

        assertThat(output.getOut())
                .contains("API request rejected: 401 GET " + path + " from ")
                .contains("(missing_api_key)").contains("(invalid_api_key)")
                .contains("API request rejected: 403 GET " + path + " from ")
                .contains("(wrong_channel, consumer checkout-web)")
                .doesNotContain(wrongKey).doesNotContain(CHECKOUT_KEY).doesNotContain(sha256(CHECKOUT_KEY));
    }

    // ------------------------------------------------------------------ helpers

    private static String keyOf(Channel channel, Caller caller) {
        boolean ecommerce = channel == Channel.ECOMMERCE;
        return switch (caller) {
            case NO_KEY -> null;
            case INVALID_KEY -> "invalid-" + UUID.randomUUID();
            case OTHER_CHANNEL -> ecommerce ? MERCHANT_KEY : CHECKOUT_KEY;
            case OTHER_MERCHANT -> ecommerce ? OTHER_CHECKOUT_KEY : OTHER_MERCHANT_KEY;
            case OWNER -> ecommerce ? CHECKOUT_KEY : MERCHANT_KEY;
        };
    }

    private EntityExchangeResult<JsonNode> call(Endpoint endpoint, String apiKey, String id, String idempotencyKey) {
        return switch (endpoint) {
            case CHECKOUT_AUTHORIZE -> authorize(apiKey, idempotencyKey);
            case CHECKOUT_GET -> get("/api/v1/checkout/payments/" + id, apiKey);
            case MERCHANT_CAPTURE -> post("/api/v1/merchant/payments/" + id + "/capture", apiKey, null, Map.of());
            case MERCHANT_VOID -> post("/api/v1/merchant/payments/" + id + "/void", apiKey, null, Map.of());
            case MERCHANT_REFUND -> post("/api/v1/merchant/payments/" + id + "/refund", apiKey, idempotencyKey,
                    Map.of("amount_minor", 1_00));
            case MERCHANT_GET -> get("/api/v1/merchant/payments/" + id, apiKey);
        };
    }

    /** Status of the payment as its own merchant sees it. */
    private String ownerView(String id) {
        EntityExchangeResult<JsonNode> view = get("/api/v1/merchant/payments/" + id, MERCHANT_KEY);
        assertThat(view.getStatus().value()).isEqualTo(200);
        return view.getResponseBody().get("status").asString() + "/"
                + view.getResponseBody().path("captured_amount_minor").asString() + "/"
                + view.getResponseBody().path("refunded_amount_minor").asString();
    }

    private EntityExchangeResult<JsonNode> authorize(String apiKey, String idempotencyKey) {
        return post("/api/v1/checkout/payments", apiKey, idempotencyKey, Map.of(
                "amount_minor", 10_00,
                "currency", "EUR",
                "psp_token", "tok_visa_4242",
                "encrypted_consumer_payload", payloadFor(idempotencyKey),
                "payload_key_id", "dev-2026-11"));
    }

    private EntityExchangeResult<JsonNode> post(String uri, String apiKey, String idempotencyKey,
                                                Map<String, Object> body) {
        return http.method(HttpMethod.POST).uri(uri)
                .headers(h -> {
                    h.setContentType(MediaType.APPLICATION_JSON);
                    if (apiKey != null) {
                        h.set("X-Api-Key", apiKey);
                    }
                    if (idempotencyKey != null) {
                        h.set("Idempotency-Key", idempotencyKey);
                    }
                })
                .body(body)
                .exchange()
                .returnResult(JsonNode.class);
    }

    private EntityExchangeResult<JsonNode> get(String uri, String apiKey) {
        return http.get().uri(URI.create(uri))
                .headers(h -> {
                    if (apiKey != null) {
                        h.set("X-Api-Key", apiKey);
                    }
                })
                .exchange()
                .returnResult(JsonNode.class);
    }

    private HttpResponse<String> management(String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Encrypted for merchant-demo: authorized by merchant-demo, a decryption failure (FAILED) for anyone else. */
    private String payloadFor(String idempotencyKey) {
        byte[] aad = AesGcmPayloadCipher.associatedData(new MerchantId("merchant-demo"),
                new IdempotencyKey(idempotencyKey));
        return Base64.getEncoder().encodeToString(cipher.encrypt("dev-2026-11",
                "{\"order_reference\":\"ORD-SEC\"}".getBytes(StandardCharsets.UTF_8), aad).ciphertext());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpResponse<String> rawPost(String path, Map<String, String> headers, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A well-formed acquirer_b event about a payment that does not exist. */
    private static String webhookBody() {
        return "{\"event_id\":\"evt_" + UUID.randomUUID().toString().replace("-", "") + "\","
                + "\"type\":\"authorization\",\"outcome\":\"approved\",\"merchant_account\":\"acqb-acct-demo\","
                + "\"merchant_reference\":\"" + UUID.randomUUID() + ":authorize\",\"psp_reference\":\"pay_1\","
                + "\"amount\":{\"value\":100,\"currency\":\"EUR\"},\"created_at\":\"" + Instant.now() + "\"}";
    }

    /** {@code t=<epoch>,v1=hex(HMAC-SHA256(secret, t + "\n" + body))}, docs/adr/0008. */
    private static String webhookSignature(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            String t = Long.toString(Instant.now().getEpochSecond());
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(
                    mac.doFinal((t + "\n" + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String secretFile(String secret) {
        try {
            Path file = Files.createTempFile("acquirer-b-secret", ".txt");
            file.toFile().deleteOnExit();
            return Files.writeString(file, secret + "\n", StandardCharsets.UTF_8).toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String newKey() {
        return "sec-" + UUID.randomUUID();
    }
}
