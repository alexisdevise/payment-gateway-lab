package com.alexis.payment;

import com.alexis.payment.adapter.in.web.webhook.PspWebhookMetrics;
import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpStub;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBPspConnector;
import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DuplicatePspEventException;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import com.alexis.payment.domain.port.out.PspEventLogPort;
import com.alexis.payment.domain.port.out.PspEventLogPort.ProcessedEvent;
import com.alexis.payment.domain.port.out.UnscopedPaymentLookupPort;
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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Signed PSP webhooks end to end (docs/adr/0008): real HTTP, the webhook security chain, PostgreSQL (Flyway V4) and
 * the acquirer_b stub for the synchronous calls that leave operations unresolved ("received"), the webhook then
 * bringing the final outcome. Covers resolution of an authorization / capture / refund, de-duplication,
 * late and contradicting events (conflict metric), cross-account and cross-PSP events, the race with the
 * reconciliation job, and every rejection before processing (401 / 404 / 413 / 415 / 400).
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
        "payment.psp.acquirer-b.read-timeout=5s",
        "payment.psp.acquirer-b.webhook.enabled=true"})
class PspWebhookIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String SIGNING_SECRET = "it-acquirer-b-signing-secret-7c1e5a9d3f";
    private static final String WEBHOOK_SECRET = "it-acquirer-b-webhook-secret-4b8e2f6a1c";
    private static final AcquirerBHttpStub PSP = new AcquirerBHttpStub(SIGNING_SECRET);
    private static final Path SIGNING_SECRET_FILE = secretFile(SIGNING_SECRET);
    private static final Path WEBHOOK_SECRET_FILE = secretFile(WEBHOOK_SECRET);
    private static final String ACCOUNT = "acqb-acct-demo";
    private static final String PSP_CODE = AcquirerBPspConnector.PSP_CODE;
    private static final String WEBHOOK_PATH = "/api/v1/psp/" + PSP_CODE + "/webhooks";

    private static final String ECOMMERCE_KEY = "dev-ecommerce-key-local";
    private static final String MERCHANT_KEY = "dev-merchant-bo-key-change-me";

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
    PspEventLogPort eventLog;
    @Autowired
    UnscopedPaymentLookupPort payments;
    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void psp(DynamicPropertyRegistry registry) {
        registry.add("payment.psp.acquirer-b.base-url", PSP::baseUrl);
        registry.add("payment.psp.acquirer-b.signing-secret-file", SIGNING_SECRET_FILE::toString);
        registry.add("payment.psp.acquirer-b.webhook.secret-file", WEBHOOK_SECRET_FILE::toString);
    }

    @BeforeEach
    void routeMerchantDemoToAcquirerB() {
        jdbc.update("insert into psp_contract (id, merchant_id, psp_code, merchant_account_ref, priority, active) "
                        + "values (?::uuid, 'merchant-demo', ?, ?, 1, true) on conflict (merchant_id, psp_code) do nothing",
                UUID.randomUUID().toString(), PSP_CODE, ACCOUNT);
        PSP.reset();
    }

    @AfterAll
    static void stopPsp() throws IOException {
        PSP.close();
        Files.deleteIfExists(SIGNING_SECRET_FILE);
        Files.deleteIfExists(WEBHOOK_SECRET_FILE);
    }

    // ------------------------------------------------------------------ resolution

    @Test
    void a_signed_webhook_resolves_an_authorization_the_acquirer_only_received(CapturedOutput output) throws Exception {
        String id = authorize(AcquirerBHttpStub.RECEIVED_TOKEN, 49_90, HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(status(id)).isEqualTo("INITIATED");
        double applied = events("applied");

        String eventId = eventId();
        String body = event(eventId, "authorization", "approved", ACCOUNT, id + ":authorize", 49_90, "pay_wh1");
        String signature = sign(body);
        HttpResponse<String> response = webhook(body, signature);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"received\"}");
        assertThat(jdbc.queryForMap("select status, psp_reference, pending_op_type from payment_transaction "
                + "where id = ?::uuid", id)).containsEntry("status", "AUTHORIZED")
                .containsEntry("psp_reference", "pay_wh1");
        assertThat(get("/api/v1/merchant/payments/" + id, MERCHANT_KEY).getResponseBody().get("status").asString())
                .isEqualTo("AUTHORIZED");
        assertThat(jdbc.queryForMap("select payment_id::text as payment_id, outcome, reason from psp_webhook_event "
                + "where psp_code = ? and event_id = ?", PSP_CODE, eventId))
                .containsEntry("payment_id", id).containsEntry("outcome", "APPLIED").containsEntry("reason", null);
        assertThat(events("applied")).isEqualTo(applied + 1);
        assertThat(output).contains("PSP webhook " + PSP_CODE + " event " + eventId)
                .doesNotContain(WEBHOOK_SECRET, signature.substring(signature.indexOf("v1=") + 3),
                        "\"merchant_account\"");
    }

    @Test
    void pending_capture_and_refund_are_resolved_by_their_webhooks() throws Exception {
        String id = authorize("tok_visa_4242", 30_00, HttpStatus.CREATED);
        PSP.answerCapturesReceived(true);
        assertThat(post("/api/v1/merchant/payments/" + id + "/capture", MERCHANT_KEY, null, Map.of()).getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(pendingOp(id)).isEqualTo("CAPTURE");

        String capture = event(eventId(), "capture", "approved", ACCOUNT, id + ":capture:3000", 30_00, "op_cap1");
        assertThat(webhook(capture, sign(capture)).statusCode()).isEqualTo(200);
        assertThat(status(id)).isEqualTo("CAPTURED");
        assertThat(pendingOp(id)).isNull();

        PSP.answerRefundsReceived(true);
        String refundKey = "refund-" + UUID.randomUUID();
        assertThat(post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY, refundKey,
                Map.of("amount_minor", 30_00)).getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(pendingOp(id)).isEqualTo("REFUND");

        String refund = event(eventId(), "refund", "approved", ACCOUNT, id + ":refund:" + refundKey, 30_00, "op_ref1");
        assertThat(webhook(refund, sign(refund)).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForMap("select status, refunded_minor, pending_op_type from payment_transaction "
                + "where id = ?::uuid", id)).containsEntry("status", "REFUNDED").containsEntry("refunded_minor", 30_00L)
                .containsEntry("pending_op_type", null);
        // A late client retry of the same refund replays the journaled result: no second refund.
        assertThat(post("/api/v1/merchant/payments/" + id + "/refund", MERCHANT_KEY, refundKey,
                Map.of("amount_minor", 30_00)).getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(operations(id, "REFUND")).isEqualTo(1);
    }

    @Test
    void a_redelivered_event_is_processed_once() throws Exception {
        String id = authorize(AcquirerBHttpStub.RECEIVED_TOKEN, 12_00, HttpStatus.SERVICE_UNAVAILABLE);
        String eventId = eventId();
        String body = event(eventId, "authorization", "approved", ACCOUNT, id + ":authorize", 12_00, "pay_dup");
        double duplicates = events("duplicate");

        assertThat(webhook(body, sign(body)).statusCode()).isEqualTo(200);
        long version = version(id);
        HttpResponse<String> again = webhook(body, sign(body)); // new signature, same event

        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).as("same answer: nothing tells it was a duplicate").isEqualTo("{\"status\":\"received\"}");
        assertThat(version(id)).isEqualTo(version);
        assertThat(operations(id, "AUTHORIZATION")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from psp_webhook_event where event_id = ?", Integer.class,
                eventId)).isEqualTo(1);
        assertThat(events("duplicate")).isEqualTo(duplicates + 1);
    }

    @Test
    void a_late_event_after_reconciliation_is_ignored_and_a_contradicting_one_raises_a_conflict(CapturedOutput output)
            throws Exception {
        PSP.respondWith(503, "{\"error\":\"down\"}");
        String id = authorize(AcquirerBHttpStub.REFUSED_TOKEN, 8_00, HttpStatus.SERVICE_UNAVAILABLE);
        PSP.reset();
        age(id);
        assertThat(reconcileOnce(id)).extracting(Outcome::resolution).containsExactly(Resolution.DECLINED);
        assertThat(status(id)).isEqualTo("FAILED");
        double conflicts = events("conflict");

        String lateId = eventId();
        String late = event(lateId, "authorization", "declined", ACCOUNT, id + ":authorize", 8_00, null);
        assertThat(webhook(late, sign(late)).statusCode()).isEqualTo(200);
        assertThat(recorded(lateId)).isEqualTo(id + "/IGNORED/already_resolved");

        String contradictingId = eventId();
        String contradicting = event(contradictingId, "authorization", "approved", ACCOUNT, id + ":authorize", 8_00,
                "pay_x");
        assertThat(webhook(contradicting, sign(contradicting)).statusCode()).isEqualTo(200);

        assertThat(status(id)).as("never overwritten").isEqualTo("FAILED");
        assertThat(recorded(contradictingId)).isEqualTo(id + "/CONFLICT/outcome_mismatch");
        assertThat(events("conflict")).isEqualTo(conflicts + 1);
        assertThat(output).contains("CONFLICTS with payment " + id);
    }

    @Test
    void events_of_another_account_or_another_psp_are_ignored() throws Exception {
        String id = authorize(AcquirerBHttpStub.RECEIVED_TOKEN, 5_00, HttpStatus.SERVICE_UNAVAILABLE);
        String otherAccountId = eventId();
        String otherAccount = event(otherAccountId, "authorization", "approved", "acqb-acct-other", id + ":authorize",
                5_00, "pay_a");
        assertThat(webhook(otherAccount, sign(otherAccount)).statusCode()).isEqualTo(200);
        assertThat(status(id)).isEqualTo("INITIATED");
        assertThat(recorded(otherAccountId)).isEqualTo(id + "/IGNORED/account_mismatch");

        // A payment of the SANDBOX PSP: the acquirer_b contract set aside for one authorization.
        jdbc.update("update psp_contract set active = false where merchant_id = 'merchant-demo' and psp_code = ?",
                PSP_CODE);
        String sandbox;
        try {
            sandbox = authorize("tok_visa_4242", 5_00, HttpStatus.CREATED);
        } finally {
            jdbc.update("update psp_contract set active = true where merchant_id = 'merchant-demo' and psp_code = ?",
                    PSP_CODE);
        }
        long version = version(sandbox);
        String crossPspId = eventId();
        String crossPsp = event(crossPspId, "authorization", "declined", ACCOUNT, sandbox + ":authorize", 5_00, null);
        assertThat(webhook(crossPsp, sign(crossPsp)).statusCode()).isEqualTo(200);
        assertThat(recorded(crossPspId)).isEqualTo(sandbox + "/IGNORED/psp_mismatch");
        assertThat(version(sandbox)).isEqualTo(version);
        assertThat(status(sandbox)).isEqualTo("AUTHORIZED");

        // A well-formed key whose payment id does not exist: recorded as ignored, with no payment attached.
        String unknownId = eventId();
        String unknown = event(unknownId, "authorization", "approved", ACCOUNT, UUID.randomUUID() + ":authorize",
                5_00, "pay_u");
        assertThat(webhook(unknown, sign(unknown)).statusCode()).isEqualTo(200);
        assertThat(recorded(unknownId)).isEqualTo("null/IGNORED/unknown_payment");
    }

    @Test
    void a_webhook_racing_the_reconciliation_replay_is_applied_once() throws Exception {
        PSP.respondWith(503, "{\"error\":\"down\"}");
        String id = authorize(AcquirerBHttpStub.REFUSED_TOKEN, 7_00, HttpStatus.SERVICE_UNAVAILABLE);
        PSP.reset();
        age(id);
        // The replay reaches the acquirer, which answers 2 s later; the webhook comes meanwhile.
        PSP.delayAfterProcessing(Duration.ofSeconds(2));
        CompletableFuture<List<Outcome>> replay = CompletableFuture.supplyAsync(() -> reconcileOnce(id));
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (PSP.requests().isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(PSP.requests()).as("replay in flight").isNotEmpty();

        String raceId = eventId();
        String body = event(raceId, "authorization", "declined", ACCOUNT, id + ":authorize", 7_00, null)
                .replace("\"created_at\"", "\"refusal_code\":101,\"created_at\"");
        assertThat(webhook(body, sign(body)).statusCode()).isEqualTo(200);

        assertThat(replay.get()).extracting(Outcome::resolution).as("lost its optimistic lock, saved nothing")
                .containsExactly(Resolution.CONCURRENT_UPDATE);
        assertThat(jdbc.queryForMap("select status, failure_code from payment_transaction where id = ?::uuid", id))
                .containsEntry("status", "FAILED").containsEntry("failure_code", "insufficient_funds");
        assertThat(operations(id, "AUTHORIZATION")).as("one outcome journaled, not two").isEqualTo(1);
        assertThat(recorded(raceId)).isEqualTo(id + "/APPLIED/null");
        assertThat(reconcileOnce(id)).as("resolved for good").isEmpty();
    }

    @Test
    void concurrent_deliveries_of_the_same_event_are_applied_once() throws Exception {
        String id = authorize(AcquirerBHttpStub.RECEIVED_TOKEN, 9_00, HttpStatus.SERVICE_UNAVAILABLE);
        String eventId = eventId();
        String body = event(eventId, "authorization", "approved", ACCOUNT, id + ":authorize", 9_00, "pay_c");

        List<CompletableFuture<Integer>> deliveries = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                    try {
                        return webhook(body, sign(body)).statusCode();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })).toList();

        assertThat(deliveries).extracting(CompletableFuture::get).as("503 only if the lock was lost twice")
                .allMatch(status -> status == 200 || status == 503).contains(200);
        assertThat(status(id)).isEqualTo("AUTHORIZED");
        assertThat(operations(id, "AUTHORIZATION")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from psp_webhook_event where event_id = ?", Integer.class,
                eventId)).isEqualTo(1);
    }

    /** The de-duplication and the atomicity rest on the database, not on the pre-check: tested at the port. */
    @Test
    void the_event_record_is_unique_and_atomic_with_the_payment_save() {
        String eventId = eventId();
        ProcessedEvent ignored = new ProcessedEvent(PSP_CODE, eventId, null, "IGNORED", "unknown_payment",
                Instant.now());
        eventLog.record(ignored, null);
        assertThatThrownBy(() -> eventLog.record(ignored, null)).as("unique (psp_code, event_id)")
                .isInstanceOf(DuplicatePspEventException.class);
        assertThatCode(() -> eventLog.record(new ProcessedEvent("SANDBOX", eventId, null, "IGNORED",
                "unknown_payment", Instant.now()), null)).as("scoped per PSP").doesNotThrowAnyException();

        // A payment save that loses its optimistic lock rolls the event row back: redelivered, applied then.
        String id = authorize(AcquirerBHttpStub.RECEIVED_TOKEN, 4_00, HttpStatus.SERVICE_UNAVAILABLE);
        PaymentTransaction stale = payments.findById(new PaymentId(UUID.fromString(id))).orElseThrow();
        jdbc.update("update payment_transaction set version = version + 1 where id = ?::uuid", id);
        stale.markAuthorized(new PspReference("pay_stale"), Instant.now());
        String other = eventId();
        assertThatThrownBy(() -> eventLog.record(new ProcessedEvent(PSP_CODE, other, stale.id(), "APPLIED", null,
                Instant.now()), stale)).isInstanceOf(ConcurrentPaymentUpdateException.class);
        assertThat(jdbc.queryForObject("select count(*) from psp_webhook_event where event_id = ?", Integer.class,
                other)).as("not marked processed").isZero();
        assertThat(status(id)).isEqualTo("INITIATED");
    }

    // ------------------------------------------------------------------ rejected before processing

    @Test
    void deliveries_are_rejected_before_any_processing_when_they_should(CapturedOutput output) throws Exception {
        String id = authorize(AcquirerBHttpStub.RECEIVED_TOKEN, 3_00, HttpStatus.SERVICE_UNAVAILABLE);
        String body = event(eventId(), "authorization", "approved", ACCOUNT, id + ":authorize", 3_00, "pay_r");
        String signature = sign(body);
        double invalid = rejections("invalid_signature");
        double stale = rejections("stale_timestamp");

        assertProblem(webhook(body, null), 401, "unauthenticated");
        assertProblem(webhook(body, "t=" + Instant.now().getEpochSecond() + ",v1=" + "0".repeat(64)), 401,
                "unauthenticated");
        assertProblem(webhook(body, sign(body, Instant.now().minus(Duration.ofMinutes(6)), WEBHOOK_SECRET)), 401,
                "unauthenticated");
        assertProblem(webhook(body, sign(body, Instant.now(), SIGNING_SECRET)), 401, "unauthenticated");
        assertProblem(webhook(body + " ", signature), 401, "unauthenticated");
        assertThat(rejections("invalid_signature")).isEqualTo(invalid + 3);
        assertThat(rejections("stale_timestamp")).isEqualTo(stale + 1);

        assertProblem(send(WEBHOOK_PATH, "text/plain", body, sign(body)), 415, "unsupported_media_type");
        String big = "{\"pad\":\"" + "x".repeat(64 * 1024) + "\"}";
        assertProblem(send(WEBHOOK_PATH, "application/json", big, sign(big)), 413, "too_large");
        HttpResponse<String> chunked = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(WEBHOOK_PATH))
                .header("Content-Type", "application/json").header("X-AcqB-Webhook-Signature", sign(big))
                .POST(HttpRequest.BodyPublishers.ofInputStream(
                        () -> new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertProblem(chunked, 413, "too_large");

        String unreadable = "{\"event_id\":\"evt_x\"}";
        assertProblem(webhook(unreadable, sign(unreadable)), 400, "invalid_request");

        for (String path : new String[]{"/api/v1/psp/SANDBOX/webhooks", "/api/v1/psp/nope/webhooks"}) {
            assertProblem(send(path, "application/json", body, sign(body)), 404, "not_found");
        }
        assertThat(status(id)).as("none of them changed anything").isEqualTo("INITIATED");
        assertThat(output).contains("PSP webhook rejected: 401 POST " + WEBHOOK_PATH)
                .contains("(missing_signature)", "(invalid_signature)", "(stale_timestamp)")
                .doesNotContain(WEBHOOK_SECRET, SIGNING_SECRET, signature.substring(signature.indexOf("v1=") + 3));
    }

    // ------------------------------------------------------------------ helpers

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(code).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                t -> assertThat(t).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE));
        assertThat(response.body()).contains("\"code\":\"" + code + "\"");
    }

    private String authorize(String token, long amount, HttpStatus expected) {
        String key = "wh-" + UUID.randomUUID();
        EntityExchangeResult<JsonNode> auth = post("/api/v1/checkout/payments", ECOMMERCE_KEY, key, Map.of(
                "amount_minor", amount, "currency", "EUR", "psp_token", token,
                "encrypted_consumer_payload", payloadFor(key), "payload_key_id", "dev-2026-11"));
        assertThat(auth.getStatus()).isEqualTo(expected);
        if (expected == HttpStatus.CREATED) {
            return auth.getResponseBody().get("payment_id").asString();
        }
        return jdbc.queryForObject("select id::text from payment_transaction where idempotency_key = ?",
                String.class, key);
    }

    private HttpResponse<String> webhook(String body, String signature) throws Exception {
        return send(WEBHOOK_PATH, "application/json", body, signature);
    }

    private HttpResponse<String> send(String path, String contentType, String body, String signature)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (signature != null) {
            request.header("X-AcqB-Webhook-Signature", signature);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String sign(String body) {
        return sign(body, Instant.now(), WEBHOOK_SECRET);
    }

    /** {@code t=<epoch>,v1=hex(HMAC-SHA256(secret, t + "\n" + body))}, docs/adr/0008. */
    private static String sign(String body, Instant at, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            String t = Long.toString(at.getEpochSecond());
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(
                    mac.doFinal((t + "\n" + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String event(String eventId, String type, String outcome, String account, String reference,
                                long amount, String pspReference) {
        return "{\"event_id\":\"" + eventId + "\",\"type\":\"" + type + "\",\"outcome\":\"" + outcome
                + "\",\"merchant_account\":\"" + account + "\",\"merchant_reference\":\"" + reference + "\","
                + (pspReference == null ? "" : "\"psp_reference\":\"" + pspReference + "\",")
                + "\"amount\":{\"value\":" + amount + ",\"currency\":\"EUR\"},\"created_at\":\"" + Instant.now() + "\"}";
    }

    private static String eventId() {
        return "evt_" + UUID.randomUUID().toString().replace("-", "");
    }

    private double events(String outcome) {
        return meters.get(PspWebhookMetrics.EVENTS).tags("psp", PSP_CODE, "outcome", outcome).counter().count();
    }

    private double rejections(String reason) {
        return meters.get(PspWebhookMetrics.REJECTIONS).tags("psp", PSP_CODE, "reason", reason).counter().count();
    }

    private String status(String id) {
        return jdbc.queryForObject("select status from payment_transaction where id = ?::uuid", String.class, id);
    }

    private String pendingOp(String id) {
        return jdbc.queryForObject("select pending_op_type from payment_transaction where id = ?::uuid", String.class,
                id);
    }

    private long version(String id) {
        return jdbc.queryForObject("select version from payment_transaction where id = ?::uuid", Long.class, id);
    }

    private int operations(String id, String type) {
        return jdbc.queryForObject("select count(*) from payment_operation where payment_id = ?::uuid and type = ?",
                Integer.class, id, type);
    }

    /** {@code <payment id or null>/<outcome>/<reason or null>} of the row recorded for this event id. */
    private String recorded(String eventId) {
        return jdbc.queryForObject("select coalesce(payment_id::text, 'null') || '/' || outcome || '/' "
                + "|| coalesce(reason, 'null') from psp_webhook_event where psp_code = ? and event_id = ?",
                String.class, PSP_CODE, eventId);
    }

    private void age(String id) {
        jdbc.update("update payment_transaction set updated_at = updated_at - interval '10 minutes', "
                + "created_at = created_at - interval '10 minutes' where id = ?::uuid", id);
    }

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

    private EntityExchangeResult<JsonNode> get(String uri, String apiKey) {
        return http.get().uri(uri).headers(h -> h.set("X-Api-Key", apiKey)).exchange().returnResult(JsonNode.class);
    }

    private String payloadFor(String idempotencyKey) {
        byte[] aad = AesGcmPayloadCipher.associatedData(new MerchantId("merchant-demo"), new IdempotencyKey(idempotencyKey));
        return Base64.getEncoder().encodeToString(cipher.encrypt("dev-2026-11",
                "{\"order_reference\":\"ORD-WH\"}".getBytes(StandardCharsets.UTF_8), aad).ciphertext());
    }

    private static Path secretFile(String secret) {
        try {
            Path file = Files.createTempFile("acquirer-b-secret", ".txt");
            return Files.writeString(file, secret + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
