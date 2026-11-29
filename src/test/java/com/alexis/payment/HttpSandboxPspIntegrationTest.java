package com.alexis.payment;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.sandbox.HttpSandboxPspApi;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspHttpStub;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspHttpStub.Recorded;
import com.alexis.payment.adapter.out.psp.sandbox.SimulatedSandboxPspApi;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The application with {@code payment.psp.sandbox.mode=http}: authorize -> capture -> refund end to end through the
 * REST API, the real connector and {@link HttpSandboxPspApi}, against a JDK HttpServer playing the PSP. Proves the
 * wiring (no in-process PSP left), the API key read from its file, the PSP keys derived from our ids, and that the
 * shopper data only travels in the authorization request.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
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
        "payment.psp.sandbox.read-timeout=5s"})
class HttpSandboxPspIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String PSP_API_KEY = "it-psp-api-key-3b7d";
    private static final SandboxPspHttpStub PSP = new SandboxPspHttpStub(PSP_API_KEY);
    private static final Path API_KEY_FILE = writeKeyFile();

    private static final String ECOMMERCE_KEY = "dev-ecommerce-key-local";
    private static final String MERCHANT_KEY = "dev-merchant-bo-key-change-me";
    private static final String CUSTOMER_EMAIL = "jane.doe@example.com";

    @Autowired
    RestTestClient http;
    @Autowired
    AesGcmPayloadCipher cipher;
    @Autowired
    ApplicationContext context;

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
    void authorize_capture_refund_over_http(CapturedOutput output) {
        assertThat(context.getBeansOfType(HttpSandboxPspApi.class)).hasSize(1);
        assertThat(context.getBeansOfType(SimulatedSandboxPspApi.class)).isEmpty();
        String key = "it-" + UUID.randomUUID();

        EntityExchangeResult<JsonNode> auth = post("/api/v1/checkout/payments", ECOMMERCE_KEY, key, Map.of(
                "amount_minor", 49_90, "currency", "EUR", "psp_token", "tok_visa_4242",
                "encrypted_consumer_payload", payloadFor(key), "payload_key_id", "dev-2026-11"));
        assertThat(auth.getStatus()).isEqualTo(HttpStatus.CREATED);
        assertThat(auth.getResponseBody().get("status").asString()).isEqualTo("AUTHORIZED");
        String id = auth.getResponseBody().get("payment_id").asString();

        EntityExchangeResult<JsonNode> capture =
                post("/api/v1/merchant/payments/" + id + "/capture", MERCHANT_KEY, null, Map.of());
        assertThat(capture.getResponseBody().get("status").asString()).isEqualTo("CAPTURED");

        String refundKey = "refund-" + UUID.randomUUID();
        EntityExchangeResult<JsonNode> refund = post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY,
                refundKey, Map.of("amount_minor", 49_90));
        assertThat(refund.getResponseBody().get("status").asString()).isEqualTo("REFUNDED");

        List<Recorded> calls = PSP.requests().stream()
                .filter(c -> c.header("Idempotency-Key") != null && c.header("Idempotency-Key").startsWith(id))
                .toList();
        assertThat(calls).extracting(c -> c.method() + " " + c.path().replaceAll("auth_[^/]+", "{auth}"))
                .containsExactly("POST /authorizations", "POST /authorizations/{auth}/captures",
                        "POST /authorizations/{auth}/refunds");
        assertThat(calls).extracting(c -> c.header("Idempotency-Key"))
                .containsExactly(id + ":authorize", id + ":capture:4990", id + ":refund:" + refundKey);
        assertThat(calls).allSatisfy(c -> {
            assertThat(c.header("X-Api-Key")).isEqualTo(PSP_API_KEY);
            assertThat(c.body()).contains("\"merchant_account\":\"sandbox-acct-demo\"");
        });
        assertThat(calls.get(0).body()).contains(CUSTOMER_EMAIL, "\"shopper_name\":\"Jane Doe\"");
        assertThat(calls.subList(1, 3)).allSatisfy(c -> assertThat(c.body()).doesNotContain(CUSTOMER_EMAIL, "Jane"));
        assertThat(PSP.simulated().refundedMinor(calls.get(1).path().split("/")[2])).isEqualTo(49_90);

        assertThat(output).doesNotContain(CUSTOMER_EMAIL, PSP_API_KEY);
    }

    // ------------------------------------------------------------------ helpers

    private EntityExchangeResult<JsonNode> post(String uri, String apiKey, String idempotencyKey,
                                                Map<String, Object> body) {
        return http.post().uri(uri)
                .headers(h -> {
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.set("X-Api-Key", apiKey);
                    if (idempotencyKey != null) {
                        h.set("Idempotency-Key", idempotencyKey);
                    }
                })
                .body(body)
                .exchange()
                .returnResult(JsonNode.class);
    }

    private String payloadFor(String idempotencyKey) {
        String json = """
                {"order_reference":"ORD-42",
                 "customer":{"email":"%s","first_name":"Jane","last_name":"Doe"},
                 "billing_address":{"line1":"1 rue de la Paix","postal_code":"75002","city":"Paris","country_code":"FR"}}
                """.formatted(CUSTOMER_EMAIL);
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
