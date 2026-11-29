package com.alexis.payment;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.MeteredPspAdapter;
import com.alexis.payment.adapter.out.psp.resilience.ResilientPspAdapter;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspConnector;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspHttpStub;
import com.alexis.payment.application.ReconciliationService;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The circuit breaker of the sandbox PSP end to end, in http mode against {@link SandboxPspHttpStub}: the PSP answers
 * 5xx until the circuit opens, then calls stop reaching it (503 + Retry-After, payment left INITIATED); once the PSP
 * is back and the wait is over, a client retry closes the circuit, and the reconciliation job resolves a payment that
 * was rejected while open, with the PSP key the short-circuited call would have carried, sent exactly once.
 */
@Testcontainers
@ActiveProfiles("local")
@AutoConfigureRestTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "PAYMENT_CRYPTO_KEY_DEV=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        "API_KEY_SHA256_CHECKOUT_WEB=180571dc3b0a005f768df736f1f36be396b48b5827f9caf4bc8352f4efdec9c6",
        "API_KEY_SHA256_MERCHANT_BACKOFFICE=f42484cc93a1f4e1fff048dbb7d6b1f0a8884901c4cd369a3d4a4123dc3c5799",
        "API_KEY_SHA256_OTHER_MERCHANT_BACKOFFICE=937158f3e31cbaa45fab25a1a6d82b119eb8e17bd9c1ffdcea3d85e1692a43cd",
        "payment.reconciliation.enabled=false",
        "payment.psp.sandbox.mode=http",
        "payment.psp.sandbox.connect-timeout=2s",
        "payment.psp.sandbox.read-timeout=5s",
        "payment.psp.resilience.sliding-window-size=4",
        "payment.psp.resilience.minimum-calls=4",
        "payment.psp.resilience.failure-rate-threshold=50",
        "payment.psp.resilience.wait-in-open=5s",
        "payment.psp.resilience.half-open-calls=1"})
class PspCircuitBreakerIntegrationTest {

    private static final Duration WAIT_IN_OPEN = Duration.ofSeconds(5);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String PSP_API_KEY = "it-psp-api-key-9c1e";
    private static final SandboxPspHttpStub PSP = new SandboxPspHttpStub(PSP_API_KEY);
    private static final Path API_KEY_FILE = writeKeyFile();

    private static final String ECOMMERCE_KEY = "dev-ecommerce-key-local";

    @Autowired
    RestTestClient http;
    @Autowired
    AesGcmPayloadCipher cipher;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ReconciliationService reconciliation;

    private final Map<String, String> payloads = new HashMap<>();

    @DynamicPropertySource
    static void psp(DynamicPropertyRegistry registry) {
        registry.add("payment.psp.sandbox.base-url", PSP::baseUrl);
        registry.add("payment.psp.sandbox.api-key-file", API_KEY_FILE::toString);
    }

    @AfterAll
    static void stopPsp() throws IOException {
        PSP.close();
        Files.deleteIfExists(API_KEY_FILE);
    }

    @Test
    void opens_on_5xx_stops_calling_then_recovers_and_reconciles_what_was_rejected_while_open()
            throws InterruptedException {
        // 0. Requests the PSP rejects (4xx) are unavailable too, but one caller can provoke them: never a PSP fault.
        PSP.respondWith(400, "{\"error\":\"bad_request\"}");
        for (int i = 0; i < 8; i++) {
            assertThat(authorize("cb-" + UUID.randomUUID()).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        }
        assertThat(PSP.requests()).hasSize(8);
        assertThat(circuitState()).as("still closed after 8 rejected requests").isEqualTo(0.0);
        PSP.reset();

        // 1. The PSP fails: 4 calls out of 4 with an unknown outcome open the circuit.
        PSP.respondWith(503, "{\"status\":\"error\"}");
        List<String> failedKeys = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String key = "cb-" + UUID.randomUUID();
            failedKeys.add(key);
            assertThat(authorize(key).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        }
        assertThat(PSP.requests()).hasSize(4);
        assertThat(circuitState()).as("open").isEqualTo(2.0);

        // 2. Open: the PSP is not called any more, the client gets a 503 with the remaining wait as Retry-After.
        String rejectedWhileOpen = "cb-" + UUID.randomUUID();
        EntityExchangeResult<JsonNode> rejected = authorize(rejectedWhileOpen);
        assertThat(rejected.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(rejected.getResponseBody().get("code").asString()).isEqualTo("psp_unavailable");
        assertThat(rejected.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("remaining open wait (<= 5 s), rounded up to a 10 s bucket").isEqualTo("10");
        assertThat(PSP.requests()).as("short-circuited: nothing sent").hasSize(4);
        assertThat(status(rejectedWhileOpen)).isEqualTo("INITIATED");
        assertThat(meters.get(MeteredPspAdapter.REQUESTS)
                .tags("psp", SandboxPspConnector.PSP_CODE, "operation", "authorize", "outcome", "circuit_open")
                .timer().count()).isEqualTo(1);

        // 3. The PSP is back; after the wait, a client retry is the half-open trial and closes the circuit.
        PSP.reset();
        Thread.sleep(WAIT_IN_OPEN.plusMillis(200));
        EntityExchangeResult<JsonNode> retry = authorize(failedKeys.getFirst());
        assertThat(retry.getStatus()).as("replay of an INITIATED payment").isEqualTo(HttpStatus.OK);
        assertThat(retry.getResponseBody().get("status").asString()).isEqualTo("AUTHORIZED");
        assertThat(circuitState()).as("closed").isEqualTo(0.0);

        // 4. The job replays the payment rejected while open, with the key the short-circuited call would have sent.
        var report = reconciliation.reconcile(new ReconcileCommand(Duration.ZERO, Duration.ofHours(24), 100,
                Duration.ofMinutes(5), Duration.ofHours(1)));
        String id = jdbc.queryForObject("select id::text from payment_transaction where idempotency_key = ?",
                String.class, rejectedWhileOpen);
        assertThat(report.outcomes()).anySatisfy(o -> {
            assertThat(o.paymentId().toString()).isEqualTo(id);
            assertThat(o.resolution()).isEqualTo(Resolution.APPROVED);
        });
        assertThat(status(rejectedWhileOpen)).isEqualTo("AUTHORIZED");
        assertThat(PSP.requests()).filteredOn(r -> (id + ":authorize").equals(r.header("Idempotency-Key")))
                .as("sent once, only once the PSP was reachable again").hasSize(1);
    }

    // ------------------------------------------------------------------ helpers

    private double circuitState() {
        return meters.get(ResilientPspAdapter.CIRCUIT_STATE).tag("psp", SandboxPspConnector.PSP_CODE).gauge().value();
    }

    private String status(String idempotencyKey) {
        return jdbc.queryForObject("select status from payment_transaction where idempotency_key = ?", String.class,
                idempotencyKey);
    }

    private EntityExchangeResult<JsonNode> authorize(String key) {
        Map<String, Object> body = Map.of("amount_minor", 12_34, "currency", "EUR", "psp_token", "tok_visa_4242",
                // Same ciphertext on a retry: the request fingerprint covers it (a new IV would be a conflicting body).
                "encrypted_consumer_payload", payloads.computeIfAbsent(key, this::payloadFor),
                "payload_key_id", "dev-2026-11");
        return http.post().uri("/api/v1/checkout/payments")
                .headers(h -> {
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.set("X-Api-Key", ECOMMERCE_KEY);
                    h.set("Idempotency-Key", key);
                })
                .body(body)
                .exchange()
                .returnResult(JsonNode.class);
    }

    private String payloadFor(String idempotencyKey) {
        String json = """
                {"order_reference":"ORD-43",
                 "customer":{"email":"cb@example.com","first_name":"Ada","last_name":"Lovelace"},
                 "billing_address":{"line1":"1 rue de la Paix","postal_code":"75002","city":"Paris","country_code":"FR"}}
                """;
        byte[] aad = AesGcmPayloadCipher.associatedData(new MerchantId("merchant-demo"), new IdempotencyKey(idempotencyKey));
        return Base64.getEncoder().encodeToString(
                cipher.encrypt("dev-2026-11", json.getBytes(StandardCharsets.UTF_8), aad).ciphertext());
    }

    private static Path writeKeyFile() {
        try {
            Path file = Files.createTempFile("psp-api-key", ".txt");
            return Files.writeString(file, PSP_API_KEY + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
