package com.alexis.payment;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.in.scheduling.ReconciliationScheduler;
import com.alexis.payment.adapter.out.psp.sandbox.SimulatedSandboxPspApi;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End to end through HTTP, Spring, Flyway and a real PostgreSQL (Testcontainers).
 * Uses the "local" profile for consumers / demo PSP contracts. The test owns its secrets (no .env in CI):
 * the AES key and the SHA-256 of the API keys below; the datasource comes from Testcontainers via @ServiceConnection.
 * The reconciliation scheduler is disabled here; its trigger is covered by {@code ReconciliationSchedulerTest}.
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
        // The reconciliation tests run the job themselves: no scheduled run may race with them.
        "payment.reconciliation.enabled=false"})
class PaymentApiIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String ECOMMERCE_KEY = "dev-ecommerce-key-local";
    private static final String MERCHANT_KEY = "dev-merchant-bo-key-change-me";
    private static final String OTHER_MERCHANT_KEY = "dev-other-merchant-key-change-me";
    private static final String CUSTOMER_EMAIL = "jane.doe@example.com";

    @Autowired
    RestTestClient http;
    @Autowired
    AesGcmPayloadCipher cipher;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    SimulatedSandboxPspApi sandboxPsp;
    @Autowired
    ReconcilePaymentsUseCase reconciliation;
    @Autowired
    ApplicationContext context;
    @LocalManagementPort
    int managementPort;

    @Test
    void full_lifecycle_authorize_capture_partial_refunds() {
        String key = newKey();
        ResponseEntity<JsonNode> auth = authorize(key, 49_90, "tok_visa_4242");

        assertThat(auth.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(auth.getBody().get("status").asString()).isEqualTo("AUTHORIZED");
        String id = auth.getBody().get("payment_id").asString();

        ResponseEntity<JsonNode> capture = merchant(MERCHANT_KEY, "/" + id + "/capture", null, Map.of());
        assertThat(capture.getBody().get("status").asString()).isEqualTo("CAPTURED");

        merchant(MERCHANT_KEY, "/" + id + "/refund", newKey(), Map.of("amount_minor", 10_00));
        ResponseEntity<JsonNode> last = merchant(MERCHANT_KEY, "/" + id + "/refund", newKey(), Map.of("amount_minor", 39_90));

        assertThat(last.getBody().get("status").asString()).isEqualTo("REFUNDED");
        assertThat(jdbc.queryForObject("select count(*) from payment_operation where payment_id = ?::uuid",
                Integer.class, id)).isEqualTo(4);
    }

    @Test
    void database_never_contains_consumer_plaintext() {
        String key = newKey();
        String id = authorize(key, 12_00, "tok_visa_4242").getBody().get("payment_id").asString();

        byte[] stored = jdbc.queryForObject("select encrypted_payload from payment_transaction where id = ?::uuid",
                byte[].class, id);
        String row = jdbc.queryForObject("select row_to_json(t)::text from payment_transaction t where id = ?::uuid",
                String.class, id);

        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(CUSTOMER_EMAIL);
        assertThat(row).doesNotContain(CUSTOMER_EMAIL).doesNotContain("Doe");
    }

    @Test
    void replay_returns_same_payment_and_conflicting_replay_is_422() {
        String key = newKey();
        String body = payloadFor(key);
        ResponseEntity<JsonNode> first = authorize(key, 20_00, "tok_visa_4242", body);
        ResponseEntity<JsonNode> replay = authorize(key, 20_00, "tok_visa_4242", body);
        ResponseEntity<JsonNode> conflict = authorize(key, 21_00, "tok_visa_4242", body);

        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.getBody().get("payment_id")).isEqualTo(first.getBody().get("payment_id"));
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(conflict.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(conflict.getBody().get("code").asString()).isEqualTo("idempotency_key_reused");
    }

    @Test
    void concurrent_requests_with_same_key_create_a_single_payment() throws Exception {
        String key = newKey();
        String body = payloadFor(key);
        List<Callable<ResponseEntity<JsonNode>>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> authorize(key, 15_00, "tok_visa_4242", body));
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (Future<ResponseEntity<JsonNode>> f : pool.invokeAll(calls)) {
                // Either created, replayed, or lost the optimistic-lock race on the INITIATED retry path.
                assertThat(f.get().getStatusCode().value()).isIn(200, 201, 409);
            }
        }

        assertThat(jdbc.queryForObject("select count(*) from payment_transaction where idempotency_key = ?",
                Integer.class, key)).isEqualTo(1);
    }

    @Test
    void concurrent_refunds_never_pay_back_more_than_recorded() throws Exception {
        ResponseEntity<JsonNode> auth = authorize(newKey(), 10_00, "tok_visa_4242");
        String id = auth.getBody().get("payment_id").asString();
        String authorizationRef = auth.getBody().get("psp_reference").asString();
        merchant(MERCHANT_KEY, "/" + id + "/capture", null, Map.of());

        // 8 distinct refunds of 3.00 race on a 10.00 capture: at most 3 may succeed, and the PSP must agree.
        List<Callable<ResponseEntity<JsonNode>>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> merchant(MERCHANT_KEY, "/" + id + "/refund", newKey(), Map.of("amount_minor", 3_00)));
        }
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (Future<ResponseEntity<JsonNode>> f : pool.invokeAll(calls)) {
                statuses.add(f.get().getStatusCode().value());
            }
        }
        assertThat(statuses).allMatch(s -> s == 200 || s == 409 || s == 422).contains(200);

        long recorded = jdbc.queryForObject("select refunded_minor from payment_transaction where id = ?::uuid",
                Long.class, id);
        assertThat(recorded).isLessThanOrEqualTo(10_00);
        assertThat(sandboxPsp.refundedMinor(authorizationRef)).as("refunded by the PSP vs recorded in payment_db")
                .isEqualTo(recorded);
        assertThat(jdbc.queryForObject("select pending_op_type from payment_transaction where id = ?::uuid",
                String.class, id)).isNull();
    }

    @Test
    void psp_decline_creates_a_failed_payment_not_an_http_error() {
        ResponseEntity<JsonNode> response = authorize(newKey(), 10_00, SimulatedSandboxPspApi.DECLINE_TOKEN);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody().get("status").asString()).isEqualTo("FAILED");
        assertThat(response.getBody().get("failure_code").asString()).isEqualTo("card_declined");
    }

    @Test
    void psp_unavailable_is_503_with_retry_after_and_payment_stays_initiated() {
        String key = newKey();
        ResponseEntity<JsonNode> response = authorize(key, 10_00, SimulatedSandboxPspApi.UNAVAILABLE_TOKEN);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotNull();
        assertThat(jdbc.queryForObject("select status from payment_transaction where idempotency_key = ?",
                String.class, key)).isEqualTo("INITIATED");
    }

    @Test
    void payload_copied_from_another_payment_is_rejected_by_aes_gcm_binding() {
        String payloadOfAnotherPayment = payloadFor(newKey());
        ResponseEntity<JsonNode> response = authorize(newKey(), 10_00, "tok_visa_4242", payloadOfAnotherPayment);

        assertThat(response.getBody().get("status").asString()).isEqualTo("FAILED");
        assertThat(response.getBody().get("failure_code").asString()).isEqualTo("invalid_consumer_payload");
    }

    @Test
    void channels_are_isolated() {
        String id = authorize(newKey(), 10_00, "tok_visa_4242").getBody().get("payment_id").asString();

        // ECOMMERCE key cannot capture
        assertThat(merchant(ECOMMERCE_KEY, "/" + id + "/capture", null, Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        // No key at all
        assertThat(merchant("wrong-key", "/" + id + "/capture", null, Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // Another merchant's back-office cannot see it (404, not 403: no existence oracle)
        assertThat(merchant(OTHER_MERCHANT_KEY, "/" + id + "/capture", null, Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void rejected_api_keys_are_logged_without_the_key_and_counted_with_uri_unknown(CapturedOutput output)
            throws Exception {
        String wrongKey = "wrong-key-" + UUID.randomUUID();
        assertThat(merchant(wrongKey, "/" + UUID.randomUUID() + "/capture", null, Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(output.getOut()).contains("API request rejected: 401 POST /api/v1/merchant/payments/")
                .contains("(invalid_api_key)").doesNotContain(wrongKey);

        String scrape = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        List<String> unauthorized = scrape.lines()
                .filter(l -> l.startsWith("http_server_requests_seconds_count{") && l.contains("status=\"401\""))
                .toList();
        assertThat(unauthorized).as("rejected before any handler: no route template").isNotEmpty()
                .allSatisfy(l -> assertThat(l).contains("uri=\"UNKNOWN\""));
        assertThat(http.get().uri("/actuator/health").exchange().returnResult(String.class).getStatus().value())
                .as("actuator only on the management port").isEqualTo(404);
    }

    @Test
    void raw_card_number_is_refused_at_the_door() {
        ResponseEntity<JsonNode> response = authorize(newKey(), 10_00, "4111111111111111");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("detail").asString()).doesNotContain("4111111111111111");
    }

    @Test
    void cannot_refund_more_than_captured() {
        String id = authorize(newKey(), 10_00, "tok_visa_4242").getBody().get("payment_id").asString();
        merchant(MERCHANT_KEY, "/" + id + "/capture", null, Map.of("amount_minor", 6_00));

        ResponseEntity<JsonNode> response = merchant(MERCHANT_KEY, "/" + id + "/refund", newKey(),
                Map.of("amount_minor", 7_00));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(response.getBody().get("code").asString()).isEqualTo("amount_exceeded");
    }

    @Test
    void reconciliation_completes_a_refund_whose_psp_answer_was_lost() {
        ResponseEntity<JsonNode> auth = authorize(newKey(), 10_00, "tok_visa_4242");
        String id = auth.getBody().get("payment_id").asString();
        String authorizationRef = auth.getBody().get("psp_reference").asString();
        merchant(MERCHANT_KEY, "/" + id + "/capture", null, Map.of());
        String refundKey = newKey();

        // The PSP refunds, but its answer is lost: the claim stays, payment_db does not know the outcome.
        sandboxPsp.loseResponses(true);
        try {
            assertThat(merchant(MERCHANT_KEY, "/" + id + "/refund", refundKey, Map.of("amount_minor", 4_00))
                    .getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            sandboxPsp.loseResponses(false);
        }
        assertThat(jdbc.queryForObject("select pending_op_type from payment_transaction where id = ?::uuid",
                String.class, id)).isEqualTo("REFUND");
        assertThat(sandboxPsp.refundedMinor(authorizationRef)).as("already paid back by the PSP").isEqualTo(4_00);
        ageUnresolvedPayment(id); // the client never retries

        List<Outcome> outcomes = reconcileOnce(id);

        assertThat(outcomes).extracting(Outcome::resolution).containsExactly(Resolution.APPROVED);
        long recorded = jdbc.queryForObject("select refunded_minor from payment_transaction where id = ?::uuid",
                Long.class, id);
        assertThat(recorded).isEqualTo(4_00);
        assertThat(sandboxPsp.refundedMinor(authorizationRef)).as("refunded by the PSP vs recorded in payment_db")
                .isEqualTo(recorded);
        assertThat(jdbc.queryForObject("select pending_op_type from payment_transaction where id = ?::uuid",
                String.class, id)).isNull();
        // A late client retry of the same refund is now a plain replay.
        ResponseEntity<JsonNode> retry = merchant(MERCHANT_KEY, "/" + id + "/refund", refundKey,
                Map.of("amount_minor", 4_00));
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(sandboxPsp.refundedMinor(authorizationRef)).isEqualTo(4_00);
    }

    @Test
    void reconciliation_completes_an_authorization_whose_psp_answer_was_lost() {
        String key = newKey();
        sandboxPsp.loseResponses(true);
        try {
            assertThat(authorize(key, 10_00, "tok_visa_4242").getStatusCode())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            sandboxPsp.loseResponses(false);
        }
        String id = jdbc.queryForObject("select id::text from payment_transaction where idempotency_key = ?",
                String.class, key);
        ageUnresolvedPayment(id);

        assertThat(reconcileOnce(id)).extracting(Outcome::resolution).containsExactly(Resolution.APPROVED);
        assertThat(jdbc.queryForObject("select status from payment_transaction where id = ?::uuid",
                String.class, id)).isEqualTo("AUTHORIZED");
        assertThat(context.getBeanNamesForType(ReconciliationScheduler.class))
                .as("payment.reconciliation.enabled=false: no scheduled trigger").isEmpty();
    }

    @Test
    void reconciliation_expires_an_old_authorization_the_psp_never_processed() {
        String key = newKey();
        // The sandbox PSP fails before processing anything: no authorization exists on its side.
        assertThat(authorize(key, 10_00, SimulatedSandboxPspApi.UNAVAILABLE_TOKEN).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        String id = jdbc.queryForObject("select id::text from payment_transaction where idempotency_key = ?",
                String.class, key);
        // Older than max-age: a replay is no longer safe, only a status lookup.
        jdbc.update("update payment_transaction set created_at = created_at - interval '2 days', "
                + "updated_at = updated_at - interval '2 days' where id = ?::uuid", id);

        assertThat(reconcileOnce(id)).extracting(Outcome::resolution).containsExactly(Resolution.EXPIRED);
        assertThat(jdbc.queryForMap("select status, failure_code from payment_transaction where id = ?::uuid", id))
                .containsEntry("status", "FAILED").containsEntry("failure_code", "reconciliation_timeout");
        assertThat(jdbc.queryForObject("select count(*) from payment_operation where payment_id = ?::uuid "
                        + "and type = 'AUTHORIZATION' and not succeeded and failure_code = 'reconciliation_timeout'",
                Long.class, id)).isEqualTo(1);
        assertThat(reconcileOnce(id)).as("resolved for good").isEmpty();
    }

    @Test
    void a_lookup_on_the_stored_psp_account_survives_a_corrected_contract() {
        ResponseEntity<JsonNode> auth = authorize(newKey(), 10_00, "tok_visa_4242");
        String id = auth.getBody().get("payment_id").asString();
        String authorizationRef = auth.getBody().get("psp_reference").asString();
        merchant(MERCHANT_KEY, "/" + id + "/capture", null, Map.of());
        String refundKey = newKey();
        sandboxPsp.loseResponses(true); // refunded by the PSP, answer lost
        try {
            merchant(MERCHANT_KEY, "/" + id + "/refund", refundKey, Map.of("amount_minor", 4_00));
        } finally {
            sandboxPsp.loseResponses(false);
        }
        assertThat(jdbc.queryForObject("select psp_merchant_account_ref from payment_transaction where id = ?::uuid",
                String.class, id)).isEqualTo("sandbox-acct-demo");
        String pspKey = id + ":refund:" + refundKey;
        // Past max-age (lookup only), and the merchant's contract now names another account.
        jdbc.update("update payment_transaction set updated_at = updated_at - interval '2 days', "
                + "pending_op_started_at = pending_op_started_at - interval '2 days' where id = ?::uuid", id);
        int corrected = jdbc.update("update psp_contract set merchant_account_ref = 'sandbox-acct-corrected' "
                + "where merchant_id = 'merchant-demo' and psp_code = 'SANDBOX'");
        assertThat(corrected).isEqualTo(1);
        try {
            assertThat(sandboxPsp.findOperation("sandbox-acct-corrected", pspKey).status())
                    .as("the PSP does not know this refund on the corrected account").isEqualTo("not_found");

            assertThat(reconcileOnce(id)).extracting(Outcome::resolution).as("found on the account it was sent on")
                    .containsExactly(Resolution.APPROVED);
        } finally {
            jdbc.update("update psp_contract set merchant_account_ref = 'sandbox-acct-demo' "
                    + "where merchant_id = 'merchant-demo' and psp_code = 'SANDBOX'");
        }
        assertThat(jdbc.queryForObject("select refunded_minor from payment_transaction where id = ?::uuid",
                Long.class, id)).isEqualTo(4_00);
        assertThat(sandboxPsp.refundedMinor(authorizationRef)).as("never released and paid back twice")
                .isEqualTo(4_00);
    }

    @Test
    void a_fruitless_lookup_defers_the_payment_without_touching_its_version() {
        String key = newKey();
        assertThat(authorize(key, 10_00, SimulatedSandboxPspApi.UNAVAILABLE_TOKEN).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        String id = jdbc.queryForObject("select id::text from payment_transaction where idempotency_key = ?",
                String.class, key);
        jdbc.update("update payment_transaction set created_at = created_at - interval '2 days', "
                + "updated_at = updated_at - interval '2 days' where id = ?::uuid", id);
        Map<String, Object> before = jdbc.queryForMap(
                "select version, updated_at from payment_transaction where id = ?::uuid", id);

        sandboxPsp.loseResponses(true); // the status lookup itself fails
        List<Outcome> first;
        try {
            first = reconcileOnce(id);
        } finally {
            sandboxPsp.loseResponses(false);
        }

        assertThat(first).extracting(Outcome::resolution).containsExactly(Resolution.UNAVAILABLE);
        Map<String, Object> after = jdbc.queryForMap("select version, updated_at, "
                + "next_lookup_at > now() + interval '4 minutes' as deferred from payment_transaction "
                + "where id = ?::uuid", id);
        assertThat(after).containsEntry("version", before.get("version"))
                .containsEntry("updated_at", before.get("updated_at")).containsEntry("deferred", true);
        assertThat(reconcileOnce(id)).as("not due yet").isEmpty();

        jdbc.update("update payment_transaction set next_lookup_at = now() - interval '1 second' where id = ?::uuid", id);
        assertThat(reconcileOnce(id)).extracting(Outcome::resolution).containsExactly(Resolution.EXPIRED);
    }

    /** Moves updated_at back, as if the payment had been left alone for an hour. */
    private void ageUnresolvedPayment(String id) {
        jdbc.update("update payment_transaction set updated_at = updated_at - interval '1 hour' where id = ?::uuid", id);
    }

    /** One run of the job with the application.yml thresholds; other tests' rows are ignored. */
    private List<Outcome> reconcileOnce(String id) {
        PaymentId paymentId = new PaymentId(UUID.fromString(id));
        return reconciliation.reconcile(new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), 100,
                        Duration.ofMinutes(5), Duration.ofHours(1)))
                .outcomes().stream().filter(o -> o.paymentId().equals(paymentId)).toList();
    }

    // ------------------------------------------------------------------ helpers

    private ResponseEntity<JsonNode> authorize(String key, long amount, String token) {
        return authorize(key, amount, token, payloadFor(key));
    }

    private ResponseEntity<JsonNode> authorize(String key, long amount, String token, String payload) {
        HttpHeaders headers = headers(ECOMMERCE_KEY);
        headers.set("Idempotency-Key", key);
        Map<String, Object> body = Map.of(
                "amount_minor", amount,
                "currency", "EUR",
                "psp_token", token,
                "encrypted_consumer_payload", payload,
                "payload_key_id", "dev-2026-11");
        return post("/api/v1/checkout/payments", headers, body);
    }

    private ResponseEntity<JsonNode> merchant(String apiKey, String path, String idempotencyKey, Map<String, Object> body) {
        HttpHeaders headers = headers(apiKey);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return post("/api/v1/merchant/payments" + path, headers, body);
    }

    /** Any status is returned as is (no exception on 4xx / 5xx), with the ProblemDetail or payment as JSON. */
    private ResponseEntity<JsonNode> post(String uri, HttpHeaders headers, Map<String, Object> body) {
        EntityExchangeResult<JsonNode> result = http.post().uri(uri)
                .headers(h -> h.addAll(headers))
                .body(body)
                .exchange()
                .returnResult(JsonNode.class);
        return new ResponseEntity<>(result.getResponseBody(), result.getResponseHeaders(), result.getStatus());
    }

    private static HttpHeaders headers(String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Api-Key", apiKey);
        return headers;
    }

    /** What the checkout app does: encrypt its own data, bound to (merchant, idempotency key). */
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

    private static String newKey() {
        return "it-" + UUID.randomUUID();
    }
}
