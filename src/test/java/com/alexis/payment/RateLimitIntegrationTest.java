package com.alexis.payment;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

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
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rate limit per consumer (adapter.in.web.ratelimit) end to end, through HTTP and a real PostgreSQL: 429
 * {@code rate_limited} ProblemDetail + {@code Retry-After} on both consumer chains, one bucket per consumer, nothing
 * reaches the controller or the database once limited, and what is not limited (401, 403, webhooks, management port).
 *
 * <p>Tiny buckets (5 tokens, 1 per second; 2 for the merchant back-office channel, which also proves the per-channel
 * override binds). A test never waits for a refill: it sends until the first 429 (bounded) and counts. Each test has
 * its own consumers (the buckets are shared by the whole class, so no two tests may spend tokens of the same one,
 * whatever the test order).
 */
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
@ActiveProfiles("local")
@AutoConfigureRestTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "PAYMENT_CRYPTO_KEY_DEV=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        "payment.reconciliation.enabled=false",
        "payment.rate-limit.capacity=5",
        "payment.rate-limit.refill-per-second=1",
        "payment.rate-limit.channels.merchant-bo.capacity=2",
        "payment.rate-limit.channels.merchant-bo.refill-per-second=1",
        "payment.psp.acquirer-b.enabled=true",
        "payment.psp.acquirer-b.base-url=http://127.0.0.1:9",
        "payment.psp.acquirer-b.webhook.enabled=true"})
class RateLimitIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String SHOP_KEY = "rl-shop-key-1";
    private static final String OTHER_SHOP_KEY = "rl-other-shop-key-2";
    private static final String THIRD_SHOP_KEY = "rl-third-shop-key-3";
    private static final String BACKOFFICE_KEY = "rl-backoffice-key-4";
    private static final String OTHER_BACKOFFICE_KEY = "rl-other-backoffice-key-5";
    private static final String BYSTANDER_BACKOFFICE_KEY = "rl-bystander-backoffice-key-6";
    private static final String WEBHOOK_SECRET = "it-acquirer-b-webhook-secret-4b8e2f6a1c";
    private static final String WEBHOOK_PATH = "/api/v1/psp/acquirer_b/webhooks";
    private static final int CAPACITY = 5;
    private static final int MAX_ATTEMPTS = 60;   // far above any capacity + refill during the test

    @DynamicPropertySource
    static void consumers(DynamicPropertyRegistry registry) {
        registry.add("payment.psp.acquirer-b.signing-secret-file", () -> secretFile("it-acquirer-b-signing-secret-7c1e5a9d3f"));
        registry.add("payment.psp.acquirer-b.webhook.secret-file", () -> secretFile(WEBHOOK_SECRET));
        String[][] consumers = {
                {"checkout-web", "ECOMMERCE", "merchant-demo", SHOP_KEY},
                {"checkout-other", "ECOMMERCE", "merchant-other", OTHER_SHOP_KEY},
                {"checkout-third", "ECOMMERCE", "merchant-demo", THIRD_SHOP_KEY},
                {"merchant-backoffice", "MERCHANT_BO", "merchant-demo", BACKOFFICE_KEY},
                {"other-merchant-backoffice", "MERCHANT_BO", "merchant-other", OTHER_BACKOFFICE_KEY},
                {"bystander-backoffice", "MERCHANT_BO", "merchant-demo", BYSTANDER_BACKOFFICE_KEY}};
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
    JdbcTemplate jdbc;
    @LocalManagementPort
    int managementPort;
    @LocalServerPort
    int serverPort;

    @Test
    void an_ecommerce_consumer_over_its_limit_gets_429_and_nothing_reaches_the_controller(CapturedOutput output)
            throws Exception {
        List<String> accepted = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        EntityExchangeResult<JsonNode> limited = null;
        for (int i = 0; i < MAX_ATTEMPTS && limited == null; i++) {
            String key = newKey();
            EntityExchangeResult<JsonNode> result = authorize(SHOP_KEY, key);
            if (result.getStatus().value() == 429) {
                limited = result;
                refused.add(key);
            } else {
                assertThat(result.getStatus().value()).isEqualTo(201);
                accepted.add(key);
            }
        }

        assertThat(limited).as("a 429 within %d requests", MAX_ATTEMPTS).isNotNull();
        assertThat(accepted.size()).as("the burst is served first").isGreaterThanOrEqualTo(CAPACITY);
        HttpHeaders headers = limited.getResponseHeaders();
        JsonNode body = limited.getResponseBody();
        assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(headers.getFirst(HttpHeaders.RETRY_AFTER)).matches("[1-9][0-9]*");
        assertThat(headers.get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(body.get("status").asInt()).isEqualTo(429);
        assertThat(body.get("code").asString()).isEqualTo("rate_limited");
        assertThat(body.get("type").asString()).isEqualTo("urn:payment-gateway:problem:rate_limited");

        // Refused at the filter: no payment row for it, one row for each accepted request (the DB is untouched).
        for (String key : refused) {
            assertThat(paymentsWithKey(key)).as("rejected request %s", key).isZero();
        }
        for (String key : accepted) {
            assertThat(paymentsWithKey(key)).isEqualTo(1);
        }
        // One bucket per consumer: the other e-commerce consumer, and the back-office, are not slowed down.
        assertThat(authorize(OTHER_SHOP_KEY, newKey()).getStatus().value()).isEqualTo(201);
        assertThat(get("/api/v1/merchant/payments/" + UUID.randomUUID(), BYSTANDER_BACKOFFICE_KEY).getStatus()
                .value()).isEqualTo(404);

        // WARN log: channel + consumer + reason; never an API key.
        assertThat(output.getAll())
                .contains("429 (rate_limited, channel ECOMMERCE, consumer checkout-web, 0 more suppressed)")
                .doesNotContain(SHOP_KEY);
        // Meter: rejected requests of the channel, no consumer id in the labels.
        List<String> meter = management("/actuator/prometheus").body().lines()
                .filter(l -> l.startsWith("payment_api_rate_limit_requests_total{")).toList();
        assertThat(meter).anySatisfy(l -> assertThat(l).contains("channel=\"ecommerce\"", "outcome=\"limited\"")
                .doesNotContain("checkout-web"));
        assertThat(meter).anySatisfy(l -> assertThat(l).contains("channel=\"ecommerce\"", "outcome=\"allowed\""));
    }

    @Test
    void the_merchant_channel_uses_its_own_override_and_is_limited_the_same_way() {
        int allowed = 0;
        EntityExchangeResult<JsonNode> limited = null;
        for (int i = 0; i < MAX_ATTEMPTS && limited == null; i++) {
            EntityExchangeResult<JsonNode> result = get("/api/v1/merchant/payments/" + UUID.randomUUID(),
                    BACKOFFICE_KEY);
            if (result.getStatus().value() == 429) {
                limited = result;
            } else {
                assertThat(result.getStatus().value()).isEqualTo(404);
                allowed++;
            }
        }

        assertThat(limited).isNotNull();
        assertThat(allowed).as("capacity 2 (override), not the default 5 (one refill at most meanwhile)")
                .isBetween(2, 4);
        assertThat(limited.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER)).matches("[1-9][0-9]*");
        assertThat(limited.getResponseBody().get("code").asString()).isEqualTo("rate_limited");
        assertThat(limited.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        // Another consumer of the same channel: its own bucket.
        assertThat(get("/api/v1/merchant/payments/" + UUID.randomUUID(), OTHER_BACKOFFICE_KEY).getStatus().value())
                .isEqualTo(404);
    }

    /** 401 and 403 are answered before the limit: they consume no token, so they cannot starve the real consumer. */
    @Test
    void unauthenticated_and_wrong_channel_requests_stay_401_and_403_and_consume_no_token() {
        for (int i = 0; i < 4 * CAPACITY; i++) {
            EntityExchangeResult<JsonNode> noKey = get("/api/v1/checkout/payments/" + UUID.randomUUID(), null);
            assertThat(noKey.getStatus().value()).isEqualTo(401);
            assertThat(noKey.getResponseBody().get("code").asString()).isEqualTo("unauthenticated");
            assertThat(get("/api/v1/checkout/payments/" + UUID.randomUUID(), "invalid-" + i).getStatus().value())
                    .isEqualTo(401);
            // A valid consumer on the other channel's URL space: 403, not 429, and no token spent.
            EntityExchangeResult<JsonNode> wrongChannel = get("/api/v1/merchant/payments/" + UUID.randomUUID(),
                    THIRD_SHOP_KEY);
            assertThat(wrongChannel.getStatus().value()).isEqualTo(403);
            assertThat(wrongChannel.getResponseBody().get("code").asString()).isEqualTo("wrong_channel");
        }

        // The whole burst is still there.
        for (int i = 0; i < CAPACITY; i++) {
            assertThat(get("/api/v1/checkout/payments/" + UUID.randomUUID(), THIRD_SHOP_KEY).getStatus().value())
                    .as("request %d", i).isEqualTo(404);
        }
    }

    /**
     * The PSP is not a consumer: validly SIGNED webhooks (they authenticate, unlike unsigned ones) are processed far
     * beyond the consumer capacity. The management port has no consumer principal either: its answers are 200.
     */
    @Test
    void signed_webhooks_and_the_management_port_are_not_rate_limited() throws Exception {
        for (int i = 0; i < 4 * CAPACITY; i++) {
            String body = webhookBody();
            HttpResponse<String> webhook = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + WEBHOOK_PATH))
                            .header("Content-Type", "application/json")
                            .header("X-AcqB-Webhook-Signature", webhookSignature(body))
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(webhook.statusCode()).as("signed webhook %d (an event about no payment: ignored)", i)
                    .isEqualTo(200);
            assertThat(management("/actuator/health").statusCode()).isEqualTo(200);
        }
    }

    // ------------------------------------------------------------------ helpers

    private int paymentsWithKey(String idempotencyKey) {
        return jdbc.queryForObject("select count(*) from payment_transaction where idempotency_key = ?",
                Integer.class, idempotencyKey);
    }

    private EntityExchangeResult<JsonNode> authorize(String apiKey, String idempotencyKey) {
        return http.method(HttpMethod.POST).uri("/api/v1/checkout/payments")
                .headers(h -> {
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.set("X-Api-Key", apiKey);
                    h.set("Idempotency-Key", idempotencyKey);
                })
                .body(Map.of(
                        "amount_minor", 10_00,
                        "currency", "EUR",
                        "psp_token", "tok_visa_4242",
                        "encrypted_consumer_payload", payloadFor(idempotencyKey),
                        "payload_key_id", "dev-2026-11"))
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

    /** Encrypted for merchant-demo (the merchant of checkout-web). */
    private String payloadFor(String idempotencyKey) {
        byte[] aad = AesGcmPayloadCipher.associatedData(new MerchantId("merchant-demo"),
                new IdempotencyKey(idempotencyKey));
        return Base64.getEncoder().encodeToString(cipher.encrypt("dev-2026-11",
                "{\"order_reference\":\"ORD-RL\"}".getBytes(StandardCharsets.UTF_8), aad).ciphertext());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String secretFile(String secret) {
        try {
            Path file = Files.createTempFile("rl-secret", ".txt");
            file.toFile().deleteOnExit();
            return Files.writeString(file, secret + "\n", StandardCharsets.UTF_8).toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A well-formed acquirer_b event about a payment that does not exist (same shape as ApiSecurityIntegrationTest). */
    private static String webhookBody() {
        return "{\"event_id\":\"evt_" + UUID.randomUUID().toString().replace("-", "") + "\","
                + "\"type\":\"authorization\",\"outcome\":\"approved\",\"merchant_account\":\"acqb-acct-demo\","
                + "\"merchant_reference\":\"" + UUID.randomUUID() + ":authorize\",\"psp_reference\":\"pay_1\","
                + "\"amount\":{\"value\":100,\"currency\":\"EUR\"},\"created_at\":\"" + Instant.now() + "\"}";
    }

    /** {@code t=<epoch>,v1=hex(HMAC-SHA256(secret, t + newline + body))}, docs/adr/0008. */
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

    private static String newKey() {
        return "rl-" + UUID.randomUUID();
    }
}
