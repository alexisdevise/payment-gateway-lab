package com.alexis.payment.adapter.out.psp.sandbox;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspApi.SandboxResult;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspHttpStub.Recorded;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;
import com.alexis.payment.domain.port.out.PspAdapterPort.AuthorizationRequest;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspLookup;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HttpSandboxPspApi} behind the real {@link SandboxPspConnector} (and its cipher), against a JDK HttpServer
 * playing the PSP ({@link SandboxPspHttpStub}). Every "outcome unknown" case must end as Unavailable (replayed later
 * with the same key, ADR-0003), never as a decline.
 */
@ExtendWith(OutputCaptureExtension.class)
class HttpSandboxPspApiTest {

    private static final String API_KEY = "psp-test-api-key-5f1c9e";
    private static final String AES_KEY = "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=";
    private static final String EMAIL = "jane.doe@example.com";
    private static final MerchantId MERCHANT = new MerchantId("merchant-demo");
    private static final PspContract CONTRACT = new PspContract(MERCHANT, "SANDBOX", "acct-demo");
    private static final Money AMOUNT = Money.of(49_90, "EUR");
    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);

    private final AesGcmPayloadCipher cipher = new AesGcmPayloadCipher(Map.of("k1", AES_KEY));
    private final JsonMapper appJson = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
    private final SandboxPspHttpStub stub = new SandboxPspHttpStub(API_KEY);
    private final HttpSandboxPspApi api = new HttpSandboxPspApi(URI.create(stub.baseUrl()), Duration.ofSeconds(2),
            READ_TIMEOUT, API_KEY);
    private final SandboxPspConnector connector = new SandboxPspConnector(cipher, appJson, api);

    @AfterEach
    void stop() {
        api.close();
        stub.close();
    }

    // ------------------------------------------------------------------ approved / refused, four operations

    @Test
    void authorize_approved_sends_the_payment_key_and_the_shopper_data_once() {
        PaymentId paymentId = PaymentId.newId();

        PspResponse response = connector.authorize(authorization(paymentId, "tok_visa_4242"));

        assertThat(response).isInstanceOf(PspResponse.Approved.class);
        Recorded call = single();
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/authorizations");
        assertThat(call.header("Idempotency-Key")).isEqualTo(paymentId + ":authorize");
        assertThat(call.header("X-Api-Key")).isEqualTo(API_KEY);
        assertThat(call.header("Content-Type")).startsWith("application/json");
        assertThat(call.body())
                .contains("\"merchant_account\":\"acct-demo\"", "\"amount_minor\":4990", "\"currency\":\"EUR\"",
                        "\"payment_method_token\":\"tok_visa_4242\"", "\"shopper_email\":\"" + EMAIL + "\"",
                        "\"shopper_name\":\"Jane Doe\"", "\"billing_country\":\"FR\"",
                        "\"merchant_order_ref\":\"ORD-42\"");
    }

    @Test
    void authorize_refused_is_a_decline_with_the_psp_reason() {
        PspResponse response = connector.authorize(authorization(PaymentId.newId(), SimulatedSandboxPspApi.DECLINE_TOKEN));

        assertThat(response).isEqualTo(new PspResponse.Declined("card_declined"));
    }

    @Test
    void follow_ups_approved_carry_their_key_the_account_and_no_shopper_data() {
        PspReference auth = new PspReference("auth_123");

        PspResponse capture = connector.capture(CONTRACT, auth, AMOUNT, "pay-1:capture:4990");
        PspResponse cancel = connector.voidAuthorization(CONTRACT, auth, "pay-1:void");
        PspResponse refund = connector.refund(CONTRACT, auth, Money.of(10_00, "EUR"), "pay-1:refund:rk-1");

        assertThat(List.of(capture, cancel, refund)).allMatch(PspResponse.Approved.class::isInstance);
        List<Recorded> calls = stub.requests();
        assertThat(calls).extracting(Recorded::path).containsExactly("/authorizations/auth_123/captures",
                "/authorizations/auth_123/cancels", "/authorizations/auth_123/refunds");
        assertThat(calls).extracting(c -> c.header("Idempotency-Key"))
                .containsExactly("pay-1:capture:4990", "pay-1:void", "pay-1:refund:rk-1");
        assertThat(calls).allSatisfy(c -> {
            assertThat(c.header("X-Api-Key")).isEqualTo(API_KEY);
            assertThat(c.body()).contains("\"merchant_account\":\"acct-demo\"")
                    .doesNotContain("shopper", EMAIL, "Jane", "ORD-42");
        });
        assertThat(calls.get(0).body()).contains("\"amount_minor\":4990", "\"currency\":\"EUR\"");
        assertThat(calls.get(2).body()).contains("\"amount_minor\":1000");
    }

    @Test
    void follow_ups_refused_are_declines() {
        stub.respondWith(200, "{\"status\":\"refused\",\"refusal_reason\":\"operation_rejected\"}");
        PspReference auth = new PspReference("auth_123");

        assertThat(connector.capture(CONTRACT, auth, AMOUNT, "k:capture:4990"))
                .isEqualTo(new PspResponse.Declined("operation_rejected"));
        assertThat(connector.voidAuthorization(CONTRACT, auth, "k:void"))
                .isEqualTo(new PspResponse.Declined("operation_rejected"));
        assertThat(connector.refund(CONTRACT, auth, AMOUNT, "k:refund:r"))
                .isEqualTo(new PspResponse.Declined("operation_rejected"));
    }

    @Test
    void refusal_reason_that_cannot_be_stored_is_replaced_by_a_fixed_code() {
        stub.respondWith(200, "{\"status\":\"refused\",\"refusal_reason\":\"" + "x".repeat(65) + "\"}");

        assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:capture:1"))
                .isEqualTo(new PspResponse.Declined(HttpSandboxPspApi.UNSPECIFIED_REFUSAL));
    }

    // ------------------------------------------------------------------ outcome unknown -> Unavailable

    @Test
    void server_errors_and_throttling_are_unavailable() {
        for (int status : new int[]{500, 502, 503, 504, 429}) {
            stub.respondWith(status, "{\"status\":\"refused\",\"refusal_reason\":\"card_declined\"}");

            assertThat(connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242")))
                    .as("HTTP %d", status).isEqualTo(PspResponse.Unavailable.pspFault("psp_http_" + status));
        }
    }

    @Test
    void pending_or_unknown_status_is_unavailable() {
        stub.respondWith(200, "{\"status\":\"pending\"}");

        assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:capture:1"))
                .as("the PSP is up: not a PSP fault").isEqualTo(new PspResponse.Unavailable("psp_no_final_outcome"));
        assertThat(connector.lookup(CONTRACT, "k:capture:1"))
                .isEqualTo(new PspLookup.Unavailable("psp_no_final_outcome", false));
    }

    @Test
    void malformed_or_incomplete_bodies_are_unavailable() {
        for (String body : new String[]{"{not json", "", "[]", "{\"psp_reference\":\"x\"}",
                "{\"status\":\"approved\"}", "{\"status\":\"approved\",\"psp_reference\":\"" + "r".repeat(129) + "\"}",
                "{\"status\":\"approved\",\"psp_reference\":\"" + "r".repeat(70_000) + "\"}"}) {
            stub.respondWith(200, body);

            assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:capture:1"))
                    .as(body.length() > 40 ? body.substring(0, 40) : body)
                    .isEqualTo(new PspResponse.Unavailable("psp_bad_response"));
        }
    }

    @Test
    void client_error_is_unavailable_never_a_decline_and_logs_the_status_only(CapturedOutput output) {
        stub.respondWith(400, "{\"status\":\"refused\",\"refusal_reason\":\"invalid_field_marker\"}");

        PspResponse response = connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242"));

        assertThat(response).as("our request is wrong: not a PSP fault")
                .isEqualTo(new PspResponse.Unavailable("psp_http_400"));
        assertThat(output).contains("Sandbox PSP authorize rejected the request with HTTP 400")
                .doesNotContain("invalid_field_marker");
    }

    @Test
    void other_client_errors_and_redirects_are_unavailable() {
        for (int status : new int[]{401, 403, 404, 409, 422, 302}) {
            stub.respondWith(status, "{\"status\":\"approved\",\"psp_reference\":\"ref_x\"}");

            assertThat(connector.refund(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:refund:r"))
                    .as("HTTP %d", status).isEqualTo(new PspResponse.Unavailable("psp_http_" + status));
        }
    }

    @Test
    void read_timeout_after_processing_is_unavailable_and_the_replay_gets_the_memoized_answer() {
        PspReference auth = new PspReference("auth_timeout");
        stub.delayAfterProcessing(READ_TIMEOUT.multipliedBy(3));

        PspResponse first = connector.refund(CONTRACT, auth, Money.of(10_00, "EUR"), "pay-2:refund:rk-9");

        assertThat(first).isEqualTo(PspResponse.Unavailable.pspFault("psp_timeout"));
        // The PSP did process it: its answer was lost on the way back.
        String processed = stub.simulated().findOperation("acct-demo", "pay-2:refund:rk-9").pspReference();
        assertThat(processed).isNotNull();

        stub.delayAfterProcessing(Duration.ZERO);
        PspResponse replay = connector.refund(CONTRACT, auth, Money.of(10_00, "EUR"), "pay-2:refund:rk-9");

        assertThat(replay).isEqualTo(new PspResponse.Approved(new PspReference(processed)));
        assertThat(stub.requests()).extracting(r -> r.header("Idempotency-Key"))
                .containsExactly("pay-2:refund:rk-9", "pay-2:refund:rk-9");
        assertThat(stub.simulated().refundedMinor("auth_timeout")).isEqualTo(10_00); // refunded once, not twice
    }

    @Test
    void body_stalling_after_the_headers_is_a_timeout(CapturedOutput output) {
        stub.stallBodyAfterHeaders(READ_TIMEOUT.multipliedBy(3));

        SandboxResult result = api.capture("acct-demo", "auth_1", 49_90, "EUR", "k:capture:4990");

        assertThat(result).isEqualTo(new SandboxResult("error", null, "psp_timeout", true));
        assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:capture:4990"))
                .isEqualTo(PspResponse.Unavailable.pspFault("psp_timeout"));
        assertThat(output).contains("Sandbox PSP capture failed: timeout");
    }

    @Test
    void any_exception_of_the_call_is_unavailable_not_a_bad_request() {
        // The JDK client rejects a header value with a line break with an unwrapped IllegalArgumentException.
        String brokenKey = "k:capture" + (char) 13 + (char) 10 + "X-Injected: 1";

        assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, brokenKey))
                .as("rejected by our client before sending: not a PSP fault")
                .isEqualTo(new PspResponse.Unavailable("psp_client_error"));
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void jvm_wide_proxy_settings_are_ignored() throws IOException {
        int deadProxyPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadProxyPort = socket.getLocalPort();
        }
        ProxySelector previous = ProxySelector.getDefault();
        ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("127.0.0.1", deadProxyPort)));
        try (var direct = new HttpSandboxPspApi(URI.create(stub.baseUrl()), Duration.ofSeconds(1), READ_TIMEOUT,
                API_KEY)) {
            assertThat(direct.capture("acct-demo", "auth_1", 49_90, "EUR", "k:capture:proxy").status())
                    .isEqualTo("approved");
        } finally {
            ProxySelector.setDefault(previous);
        }
    }

    @Test
    void approved_reference_outside_the_allow_list_is_unavailable() {
        for (String reference : new String[]{"ref with space", "ref<script>", "réf", "ref/../x", "ref" + (char) 0}) {
            stub.respondWith(200, "{\"status\":\"approved\",\"psp_reference\":\"" + reference + "\"}");

            assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:capture:1"))
                    .as(reference).isInstanceOf(PspResponse.Unavailable.class);
        }
        stub.respondWith(200, "{\"status\":\"approved\",\"psp_reference\":\"cap_A-1.b:2\"}");
        assertThat(connector.capture(CONTRACT, new PspReference("auth_1"), AMOUNT, "k:capture:1"))
                .isEqualTo(new PspResponse.Approved(new PspReference("cap_A-1.b:2")));
    }

    @Test
    void connection_refused_is_unavailable() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try (var unreachable = new HttpSandboxPspApi(URI.create("http://127.0.0.1:" + closedPort),
                Duration.ofSeconds(1), READ_TIMEOUT, API_KEY)) {
            var offline = new SandboxPspConnector(cipher, appJson, unreachable);

            assertThat(offline.authorize(authorization(PaymentId.newId(), "tok_visa_4242")))
                    .isEqualTo(PspResponse.Unavailable.pspFault("psp_unreachable"));
            assertThat(offline.lookup(CONTRACT, "k:authorize"))
                    .isEqualTo(new PspLookup.Unavailable("psp_unreachable", true));
        }
    }

    // ------------------------------------------------------------------ lookup

    @Test
    void lookup_finds_the_processed_operation_on_its_account() {
        PaymentId paymentId = PaymentId.newId();
        var approved = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        stub.reset();

        PspLookup found = connector.lookup(CONTRACT, paymentId + ":authorize");

        assertThat(found).isEqualTo(new PspLookup.Found(approved));
        Recorded call = single();
        assertThat(call.method()).isEqualTo("GET");
        assertThat(call.path()).isEqualTo("/operations");
        // URI template variables are strictly encoded (':' -> %3A); the stub decodes them.
        assertThat(call.query())
                .isEqualTo("merchant_account=acct-demo&idempotency_key=" + paymentId + "%3Aauthorize");
        assertThat(call.header("X-Api-Key")).isEqualTo(API_KEY);
    }

    @Test
    void lookup_of_a_declined_operation_is_found_declined() {
        PaymentId paymentId = PaymentId.newId();
        connector.authorize(authorization(paymentId, SimulatedSandboxPspApi.DECLINE_TOKEN));

        assertThat(connector.lookup(CONTRACT, paymentId + ":authorize"))
                .isEqualTo(new PspLookup.Found(new PspResponse.Declined("card_declined")));
    }

    @Test
    void lookup_404_not_found_is_not_found_and_scoped_to_the_account() {
        PaymentId paymentId = PaymentId.newId();
        connector.authorize(authorization(paymentId, "tok_visa_4242"));
        var otherAccount = new PspContract(MERCHANT, "SANDBOX", "acct-other");

        assertThat(connector.lookup(CONTRACT, "never-sent:authorize")).isInstanceOf(PspLookup.NotFound.class);
        assertThat(connector.lookup(otherAccount, paymentId + ":authorize")).isInstanceOf(PspLookup.NotFound.class);
    }

    @Test
    void lookup_server_error_is_unavailable() {
        stub.respondWith(503, "{\"status\":\"not_found\"}");

        assertThat(connector.lookup(CONTRACT, "k:authorize")).isEqualTo(new PspLookup.Unavailable("psp_http_503", true));
    }

    @Test
    void lookup_bare_404_or_not_found_without_404_proves_nothing() {
        // A wrong base path or a proxy answers 404 too: it must never expire a real authorization.
        for (String body : new String[]{null, "<html>Not Found</html>", "{\"error\":\"no_route\"}"}) {
            stub.respondWith(404, body);
            assertThat(connector.lookup(CONTRACT, "k:authorize")).as(String.valueOf(body))
                    .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
        }
        stub.respondWith(200, "{\"status\":\"not_found\"}");
        assertThat(connector.lookup(CONTRACT, "k:authorize"))
                .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
    }

    @Test
    void lookup_read_timeout_is_unavailable() {
        stub.delayAfterProcessing(READ_TIMEOUT.multipliedBy(3));

        assertThat(connector.lookup(CONTRACT, "k:authorize")).isEqualTo(new PspLookup.Unavailable("psp_timeout", true));
    }

    // ------------------------------------------------------------------ logs

    @Test
    void logs_never_carry_bodies_shopper_data_or_the_api_key(CapturedOutput output) {
        PaymentId paymentId = PaymentId.newId();
        connector.authorize(authorization(paymentId, "tok_visa_4242"));
        connector.capture(CONTRACT, new PspReference("auth_log_ref"), AMOUNT, paymentId + ":capture:4990");
        connector.lookup(CONTRACT, paymentId + ":authorize");
        stub.respondWith(400, "{\"error\":\"echo " + EMAIL + "\"}");
        connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242"));
        stub.respondWith(500, "{\"error\":\"echo " + EMAIL + "\"}");
        connector.refund(CONTRACT, new PspReference("auth_log_ref"), AMOUNT, "k:refund:r");
        stub.respondWith(200, "{bad json " + EMAIL);
        connector.voidAuthorization(CONTRACT, new PspReference("auth_log_ref"), "k:void");
        stub.reset();
        stub.delayAfterProcessing(READ_TIMEOUT.multipliedBy(3));
        connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242"));

        assertThat(output).contains("HTTP 400", "HTTP 500", "timeout")
                .doesNotContain(EMAIL, "Jane", "Doe", "ORD-42", API_KEY, "tok_visa_4242", "shopper_",
                        "merchant_account", "auth_log_ref", "\"status\"");
    }

    // ------------------------------------------------------------------ helpers

    private Recorded single() {
        assertThat(stub.requests()).hasSize(1);
        return stub.requests().getFirst();
    }

    private AuthorizationRequest authorization(PaymentId paymentId, String token) {
        var key = new IdempotencyKey("order-" + paymentId);
        String consumer = """
                {"order_reference":"ORD-42",
                 "customer":{"email":"%s","first_name":"Jane","last_name":"Doe"},
                 "billing_address":{"line1":"1 rue de la Paix","postal_code":"75002","city":"Paris","country_code":"FR"}}
                """.formatted(EMAIL);
        var payload = cipher.encrypt("k1", consumer.getBytes(StandardCharsets.UTF_8),
                AesGcmPayloadCipher.associatedData(MERCHANT, key));
        return new AuthorizationRequest(CONTRACT, paymentId, MERCHANT, key, AMOUNT, new PspToken(token), payload);
    }
}
