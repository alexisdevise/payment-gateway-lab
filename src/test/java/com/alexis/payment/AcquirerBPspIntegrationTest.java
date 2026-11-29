package com.alexis.payment;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpStub;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpStub.Recorded;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBPspConnector;
import com.alexis.payment.adapter.out.psp.resilience.ResilientPspAdapter;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The second connector end to end: a merchant whose highest-priority contract has {@code psp_code = acquirer_b} is
 * routed to {@link AcquirerBPspConnector} (over HTTP, against {@link AcquirerBHttpStub}, which checks every
 * signature), with nothing changed in the domain or the application. The demo contract is inserted by this test
 * only (no seed, no migration). Covers authorize -> capture -> refund through the REST API, the per-PSP guards and
 * meters, and an asynchronous refund ("received") resolved later by the reconciliation job through a status lookup,
 * without a second refund.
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
        "payment.psp.acquirer-b.enabled=true",
        "payment.psp.acquirer-b.connect-timeout=2s",
        "payment.psp.acquirer-b.read-timeout=5s"})
class AcquirerBPspIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String SECRET = "it-acquirer-b-signing-secret-7c1e5a9d3f";
    private static final AcquirerBHttpStub PSP = new AcquirerBHttpStub(SECRET);
    private static final Path SECRET_FILE = writeSecretFile();
    private static final String ACCOUNT = "acqb-acct-demo";

    private static final String ECOMMERCE_KEY = "dev-ecommerce-key-local";
    private static final String MERCHANT_KEY = "dev-merchant-bo-key-change-me";
    private static final String CUSTOMER_EMAIL = "jane.doe@example.com";

    @Autowired
    RestTestClient http;
    @Autowired
    AesGcmPayloadCipher cipher;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ReconcilePaymentsUseCase reconciliation;
    @Autowired
    ApplicationContext context;

    @DynamicPropertySource
    static void psp(DynamicPropertyRegistry registry) {
        registry.add("payment.psp.acquirer-b.base-url", PSP::baseUrl);
        registry.add("payment.psp.acquirer-b.signing-secret-file", SECRET_FILE::toString);
    }

    /** merchant-demo now prefers acquirer_b (priority 1 < the seeded SANDBOX contract's 10). */
    @BeforeEach
    void routeMerchantDemoToAcquirerB() {
        jdbc.update("insert into psp_contract (id, merchant_id, psp_code, merchant_account_ref, priority, active) "
                + "values (?::uuid, 'merchant-demo', ?, ?, 1, true) on conflict (merchant_id, psp_code) do nothing",
                UUID.randomUUID().toString(), AcquirerBPspConnector.PSP_CODE, ACCOUNT);
        PSP.reset();
    }

    @AfterAll
    static void stopPsp() throws IOException {
        PSP.close();
        Files.deleteIfExists(SECRET_FILE);
    }

    @Test
    void authorize_capture_refund_through_the_second_connector(CapturedOutput output) {
        assertThat(context.getBeansOfType(PspConnector.class).values()).extracting(PspConnector::pspCode)
                .containsExactlyInAnyOrder("SANDBOX", AcquirerBPspConnector.PSP_CODE);
        String key = "it-" + UUID.randomUUID();

        EntityExchangeResult<JsonNode> auth = post("/api/v1/checkout/payments", ECOMMERCE_KEY, key, Map.of(
                "amount_minor", 49_90, "currency", "EUR", "psp_token", "tok_visa_4242",
                "encrypted_consumer_payload", payloadFor(key), "payload_key_id", "dev-2026-11"));
        assertThat(auth.getStatus()).isEqualTo(HttpStatus.CREATED);
        assertThat(auth.getResponseBody().get("status").asString()).isEqualTo("AUTHORIZED");
        String id = auth.getResponseBody().get("payment_id").asString();
        String pspId = auth.getResponseBody().get("psp_reference").asString();
        assertThat(pspId).as("the acquirer's payment id, stored as the PspReference").startsWith("pay_");
        assertThat(jdbc.queryForMap("select psp_code, psp_merchant_account_ref, psp_reference "
                + "from payment_transaction where id = ?::uuid", id))
                .containsEntry("psp_code", AcquirerBPspConnector.PSP_CODE)
                .containsEntry("psp_merchant_account_ref", ACCOUNT).containsEntry("psp_reference", pspId);

        assertThat(post("/api/v1/merchant/payments/" + id + "/capture", MERCHANT_KEY, null, Map.of())
                .getResponseBody().get("status").asString()).isEqualTo("CAPTURED");
        String refundKey = "refund-" + UUID.randomUUID();
        assertThat(post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY, refundKey,
                Map.of("amount_minor", 49_90)).getResponseBody().get("status").asString()).isEqualTo("REFUNDED");

        List<Recorded> calls = PSP.requests();
        assertThat(calls).extracting(c -> c.method() + " " + c.rawPath().replace(pspId, "{pspId}"))
                .containsExactly("POST /v2/payments", "POST /v2/payments/{pspId}/captures",
                        "POST /v2/payments/{pspId}/refunds");
        assertThat(calls).extracting(c -> c.header("Idempotency-Key"))
                .containsExactly(id + ":authorize", id + ":capture:4990", id + ":refund:" + refundKey);
        assertThat(calls).allSatisfy(c -> {
            assertThat(c.header("X-AcqB-Signature")).startsWith("v1=");
            assertThat(c.body()).contains("\"account\":\"" + ACCOUNT + "\"");
        });
        assertThat(PSP.rejectedSignatures()).isZero();
        assertThat(calls.get(0).body()).contains(CUSTOMER_EMAIL, "\"merchant_reference\":\"" + id + "\"");
        assertThat(calls.subList(1, 3)).allSatisfy(c -> assertThat(c.body()).doesNotContain(CUSTOMER_EMAIL, "Jane"));
        assertThat(PSP.refundedMinor(pspId)).isEqualTo(49_90);

        // Guards and meters per PSP, built from the deployed connectors: nothing to configure for a new one.
        assertThat(meters.find(ResilientPspAdapter.CIRCUIT_STATE).tag("psp", AcquirerBPspConnector.PSP_CODE).gauge())
                .isNotNull();
        assertThat(meters.find("payment.psp.requests").tags("psp", AcquirerBPspConnector.PSP_CODE,
                "operation", "refund", "outcome", "approved").timer()).isNotNull();
        assertThat(meters.find("payment.psp.approved.amount.minor").tags("psp", AcquirerBPspConnector.PSP_CODE,
                "operation", "capture", "currency", "EUR").counter().count()).isGreaterThanOrEqualTo(49_90);

        assertThat(output).doesNotContain(CUSTOMER_EMAIL, SECRET);
    }

    @Test
    void a_refund_answered_received_is_resolved_by_the_reconciliation_lookup_without_a_second_refund() {
        String key = "it-" + UUID.randomUUID();
        EntityExchangeResult<JsonNode> auth = post("/api/v1/checkout/payments", ECOMMERCE_KEY, key, Map.of(
                "amount_minor", 30_00, "currency", "EUR", "psp_token", "tok_visa_4242",
                "encrypted_consumer_payload", payloadFor(key), "payload_key_id", "dev-2026-11"));
        String id = auth.getResponseBody().get("payment_id").asString();
        String pspId = auth.getResponseBody().get("psp_reference").asString();
        post("/api/v1/merchant/payments/" + id + "/capture", MERCHANT_KEY, null, Map.of());
        String refundKey = "refund-" + UUID.randomUUID();

        PSP.answerRefundsReceived(true);
        EntityExchangeResult<JsonNode> refund = post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY,
                refundKey, Map.of("amount_minor", 12_00));

        assertThat(refund.getStatus()).as("accepted, final result later: never reported as refunded")
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(jdbc.queryForMap("select pending_op_type, refunded_minor from payment_transaction "
                + "where id = ?::uuid", id)).containsEntry("pending_op_type", "REFUND").containsEntry("refunded_minor", 0L);

        PSP.settleReceived(); // the acquirer pays back later
        assertThat(PSP.refundedMinor(pspId)).isEqualTo(12_00);
        // Past max-age: no replay, a status lookup in the acquirer's records.
        jdbc.update("update payment_transaction set updated_at = updated_at - interval '2 days', "
                + "pending_op_started_at = pending_op_started_at - interval '2 days' where id = ?::uuid", id);
        PSP.reset();

        assertThat(reconcileOnce(id)).extracting(Outcome::resolution).containsExactly(Resolution.APPROVED);

        assertThat(PSP.requests()).extracting(c -> c.method() + " " + c.rawPath().replace(pspId, "{pspId}"))
                .as("lookups only, the refund is not sent again")
                .containsExactly("GET /v2/payments", "GET /v2/payments/{pspId}/operations");
        assertThat(jdbc.queryForMap("select pending_op_type, refunded_minor from payment_transaction "
                + "where id = ?::uuid", id)).containsEntry("pending_op_type", null).containsEntry("refunded_minor", 12_00L);
        assertThat(PSP.refundedMinor(pspId)).as("refunded by the acquirer vs recorded in payment_db").isEqualTo(12_00);
        assertThat(reconcileOnce(id)).as("resolved for good").isEmpty();

        // A late client retry of the same refund is a plain replay, still one refund at the acquirer.
        EntityExchangeResult<JsonNode> retry = post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY,
                refundKey, Map.of("amount_minor", 12_00));
        assertThat(retry.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(PSP.refundedMinor(pspId)).isEqualTo(12_00);
    }

    @Test
    void a_failing_operations_search_never_abandons_the_refund_claim() {
        String key = "it-" + UUID.randomUUID();
        EntityExchangeResult<JsonNode> auth = post("/api/v1/checkout/payments", ECOMMERCE_KEY, key, Map.of(
                "amount_minor", 20_00, "currency", "EUR", "psp_token", "tok_visa_4242",
                "encrypted_consumer_payload", payloadFor(key), "payload_key_id", "dev-2026-11"));
        String id = auth.getResponseBody().get("payment_id").asString();
        String pspId = auth.getResponseBody().get("psp_reference").asString();
        post("/api/v1/merchant/payments/" + id + "/capture", MERCHANT_KEY, null, Map.of());
        PSP.answerRefundsReceived(true);
        assertThat(post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY, "refund-" + UUID.randomUUID(),
                Map.of("amount_minor", 5_00)).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        PSP.settleReceived();
        jdbc.update("update payment_transaction set updated_at = updated_at - interval '2 days', "
                + "pending_op_started_at = pending_op_started_at - interval '2 days' where id = ?::uuid", id);

        // The payment search works, only the operations search fails: 5xx, then a 404 (account mismatch).
        for (int status : new int[]{503, 404}) {
            PSP.answerOperationsSearchWith(status, "{\"error\":\"x\"}");
            assertThat(reconcileOnce(id)).as("HTTP %d", status).extracting(Outcome::resolution)
                    .containsExactly(Resolution.UNAVAILABLE);
            assertThat(jdbc.queryForMap("select pending_op_type, refunded_minor from payment_transaction "
                    + "where id = ?::uuid", id)).as("claim kept, never abandoned")
                    .containsEntry("pending_op_type", "REFUND").containsEntry("refunded_minor", 0L);
            jdbc.update("update payment_transaction set next_lookup_at = null where id = ?::uuid", id); // no backoff
        }

        PSP.answerOperationsSearchWith(null, null);
        assertThat(reconcileOnce(id)).extracting(Outcome::resolution).containsExactly(Resolution.APPROVED);
        assertThat(jdbc.queryForObject("select refunded_minor from payment_transaction where id = ?::uuid",
                Long.class, id)).isEqualTo(5_00);
        assertThat(PSP.refundedMinor(pspId)).isEqualTo(5_00);
    }

    // ------------------------------------------------------------------ helpers

    private List<Outcome> reconcileOnce(String id) {
        PaymentId paymentId = new PaymentId(UUID.fromString(id));
        return reconciliation.reconcile(new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), 100,
                        Duration.ofMinutes(5), Duration.ofHours(1)))
                .outcomes().stream().filter(o -> o.paymentId().equals(paymentId)).toList();
    }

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

    private static Path writeSecretFile() {
        try {
            Path file = Files.createTempFile("acquirer-b-secret", ".txt");
            return Files.writeString(file, SECRET + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
