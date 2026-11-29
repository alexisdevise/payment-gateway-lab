package com.alexis.payment.adapter.out.psp.acquirerb;

import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpStub.Recorded;
import com.alexis.payment.domain.model.EncryptedPayload;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AcquirerBPspConnector} + {@link AcquirerBHttpClient} (and the real cipher) against {@link AcquirerBHttpStub},
 * which checks every signature on its own. "received" and every unknown outcome must end as Unavailable, never as an
 * approval or a decline.
 */
@ExtendWith(OutputCaptureExtension.class)
class AcquirerBPspConnectorTest {

    private static final String SECRET = "acqb-test-signing-secret-0123456789abcdef";
    private static final String AES_KEY = "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=";
    private static final String EMAIL = "jane.doe@example.com";
    private static final MerchantId MERCHANT = new MerchantId("merchant-demo");
    private static final PspContract CONTRACT = new PspContract(MERCHANT, AcquirerBPspConnector.PSP_CODE, "acqb-acct-1");
    private static final Money AMOUNT = Money.of(49_90, "EUR");
    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);

    private final AesGcmPayloadCipher cipher = new AesGcmPayloadCipher(Map.of("k1", AES_KEY));
    private final JsonMapper appJson = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
    private final AcquirerBHttpStub stub = new AcquirerBHttpStub(SECRET);
    private final AcquirerBHttpClient client = client(stub.baseUrl(), SECRET, Clock.systemUTC());
    private final AcquirerBPspConnector connector = new AcquirerBPspConnector(cipher, appJson, client);

    @AfterEach
    void stop() {
        client.close();
        stub.close();
    }

    // ------------------------------------------------------------------ authorize

    @Test
    void authorize_creates_a_manual_capture_payment_with_the_payment_key_and_the_shopper_data() {
        PaymentId paymentId = PaymentId.newId();

        PspResponse response = connector.authorize(authorization(paymentId, "tok_visa_4242"));

        assertThat(response).isInstanceOf(PspResponse.Approved.class);
        assertThat(((PspResponse.Approved) response).reference().value()).startsWith("pay_");
        Recorded call = single();
        assertThat(call.method() + " " + call.rawPath()).isEqualTo("POST /v2/payments");
        assertThat(call.header("Idempotency-Key")).isEqualTo(paymentId + ":authorize");
        assertThat(call.header("Content-Type")).startsWith("application/json");
        assertThat(call.body())
                .contains("\"account\":\"acqb-acct-1\"", "\"merchant_reference\":\"" + paymentId + "\"",
                        "\"amount\":{\"value\":4990,\"currency\":\"EUR\"}", "\"capture_mode\":\"manual\"",
                        "\"payment_method\":{\"token\":\"tok_visa_4242\"}", "\"email\":\"" + EMAIL + "\"",
                        "\"name\":\"Jane Doe\"", "\"country\":\"FR\"", "\"order_reference\":\"ORD-42\"")
                .doesNotContain("rue de la Paix", "75002", "amount_minor");
    }

    @Test
    void authorize_refused_maps_the_numeric_code_and_received_is_unavailable_not_a_psp_fault() {
        assertThat(connector.authorize(authorization(PaymentId.newId(), AcquirerBHttpStub.REFUSED_TOKEN)))
                .isEqualTo(new PspResponse.Declined("insufficient_funds"));
        assertThat(connector.authorize(authorization(PaymentId.newId(), AcquirerBHttpStub.RECEIVED_TOKEN)))
                .isEqualTo(new PspResponse.Unavailable(AcquirerBPspConnector.RECEIVED, null, false));
    }

    @Test
    void undecryptable_payload_is_declined_before_any_call() {
        AuthorizationRequest valid = authorization(PaymentId.newId(), "tok_visa_4242");
        byte[] tampered = valid.encryptedPayload().ciphertext().clone();
        tampered[tampered.length - 1] ^= 1;
        var request = new AuthorizationRequest(CONTRACT, valid.paymentId(), MERCHANT, valid.idempotencyKey(), AMOUNT,
                valid.pspToken(), new EncryptedPayload(tampered, valid.encryptedPayload().keyId()));

        assertThat(connector.authorize(request)).isEqualTo(new PspResponse.Declined(PspConnector.INVALID_CONSUMER_PAYLOAD));
        assertThat(stub.requests()).isEmpty();
    }

    // ------------------------------------------------------------------ signature

    @Test
    void every_request_is_signed_over_timestamp_method_path_query_and_body() throws Exception {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        connector.capture(CONTRACT, auth.reference(), AMOUNT, paymentId + ":capture:4990");
        connector.lookup(CONTRACT, paymentId + ":capture:4990");

        assertThat(stub.rejectedSignatures()).isZero();
        assertThat(stub.requests()).hasSize(4).allSatisfy(call -> {
            String timestamp = call.header("X-AcqB-Timestamp");
            assertThat(Long.parseLong(timestamp)).isCloseTo(Instant.now().getEpochSecond(),
                    org.assertj.core.data.Offset.offset(60L));
            String target = call.rawQuery() == null ? call.rawPath() : call.rawPath() + "?" + call.rawQuery();
            String key = call.header("Idempotency-Key") == null ? "" : call.header("Idempotency-Key");
            assertThat(call.header("X-AcqB-Signature")).isEqualTo("v1=" + hmac(timestamp + "\n" + call.method() + "\n"
                    + target + "\n" + key + "\n" + call.body()));
        });
        assertThat(stub.requests().get(0).header("Idempotency-Key")).as("the key line is signed")
                .isEqualTo(paymentId + ":authorize");
        assertThat(stub.requests().get(2).rawQuery()).as("the query is signed too")
                .isEqualTo("merchant_reference=" + paymentId + "&account=acqb-acct-1");
        assertThat(stub.requests().get(3).rawQuery())
                .isEqualTo("idempotency_key=" + paymentId + "%3Acapture%3A4990&account=acqb-acct-1");
    }

    @Test
    void a_wrong_secret_or_a_stale_timestamp_is_rejected_by_the_acquirer_as_our_fault() {
        PspReference auth = new PspReference("pay_x");
        try (var wrongSecret = client(stub.baseUrl(), SECRET.replace('a', 'b'), Clock.systemUTC());
             var staleClock = client(stub.baseUrl(), SECRET,
                     Clock.fixed(Instant.now().minus(Duration.ofMinutes(10)), ZoneOffset.UTC))) {
            for (AcquirerBHttpClient signer : List.of(wrongSecret, staleClock)) {
                var signed = new AcquirerBPspConnector(cipher, appJson, signer);
                assertThat(signed.capture(CONTRACT, auth, AMOUNT, "k:capture:1"))
                        .isEqualTo(new PspResponse.Unavailable("psp_http_401"));
            }
        }
        assertThat(stub.rejectedSignatures()).isEqualTo(2);
    }

    @Test
    void a_request_whose_idempotency_key_is_changed_after_signing_is_rejected() throws Exception {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        connector.refund(CONTRACT, auth.reference(), Money.of(1_00, "EUR"), paymentId + ":refund:rk-sig");
        Recorded signed = stub.requests().get(1);

        // Same signed bytes sent again by hand: accepted as is (memoized replay, no second refund) ...
        assertThat(resend(signed, signed.header("Idempotency-Key"))).isEqualTo(201);
        assertThat(stub.rejectedSignatures()).isZero();
        // ... rejected once the key is rewritten (it would have been a second refund).
        assertThat(resend(signed, paymentId + ":refund:rk-other")).isEqualTo(401);
        assertThat(stub.rejectedSignatures()).isEqualTo(1);
        assertThat(stub.refundedMinor(auth.reference().value())).isEqualTo(1_00);
    }

    // ------------------------------------------------------------------ follow-ups

    @Test
    void follow_ups_target_the_psp_payment_id_with_their_key_the_account_and_no_shopper_data() {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        String pspId = auth.reference().value();
        stub.reset();

        PspResponse capture = connector.capture(CONTRACT, auth.reference(), AMOUNT, paymentId + ":capture:4990");
        PspResponse refund = connector.refund(CONTRACT, auth.reference(), Money.of(10_00, "EUR"),
                paymentId + ":refund:rk-1");
        PspResponse reversal = connector.voidAuthorization(CONTRACT, auth.reference(), paymentId + ":void");

        assertThat(List.of(capture, refund, reversal)).allSatisfy(r -> assertThat(r)
                .isInstanceOfSatisfying(PspResponse.Approved.class, a -> assertThat(a.reference().value())
                        .startsWith("op_")));
        List<Recorded> calls = stub.requests();
        assertThat(calls).extracting(Recorded::rawPath).containsExactly("/v2/payments/" + pspId + "/captures",
                "/v2/payments/" + pspId + "/refunds", "/v2/payments/" + pspId + "/reversals");
        assertThat(calls).extracting(c -> c.header("Idempotency-Key"))
                .containsExactly(paymentId + ":capture:4990", paymentId + ":refund:rk-1", paymentId + ":void");
        assertThat(calls).allSatisfy(c -> assertThat(c.body()).contains("\"account\":\"acqb-acct-1\"")
                .doesNotContain("shopper", EMAIL, "Jane", "ORD-42", "tok_visa_4242"));
        assertThat(calls.get(0).body()).contains("\"amount\":{\"value\":4990,\"currency\":\"EUR\"}");
        assertThat(calls.get(1).body()).contains("\"amount\":{\"value\":1000,\"currency\":\"EUR\"}");
        assertThat(calls.get(2).body()).isEqualTo("{\"account\":\"acqb-acct-1\"}");
        assertThat(stub.refundedMinor(pspId)).isEqualTo(10_00);
    }

    @Test
    void refusal_codes_map_to_bounded_failure_codes() {
        PspReference auth = new PspReference("pay_1");
        Map<String, String> expected = Map.of(
                "{\"status\":\"refused\",\"refusal_code\":201}", "amount_exceeds_authorization",
                "{\"status\":\"refused\",\"refusal_code\":202}", "amount_exceeds_captured",
                "{\"status\":\"refused\",\"refusal_code\":200}", "authorization_expired",
                "{\"status\":\"refused\",\"refusal_code\":999}", AcquirerBPspConnector.UNSPECIFIED_REFUSAL,
                "{\"status\":\"refused\"}", AcquirerBPspConnector.UNSPECIFIED_REFUSAL);
        expected.forEach((body, code) -> {
            stub.respondWith(200, body);
            assertThat(connector.capture(CONTRACT, auth, AMOUNT, "k:capture:1")).as(body)
                    .isEqualTo(new PspResponse.Declined(code));
            assertThat(connector.voidAuthorization(CONTRACT, auth, "k:void")).isEqualTo(new PspResponse.Declined(code));
            assertThat(connector.refund(CONTRACT, auth, AMOUNT, "k:refund:r")).isEqualTo(new PspResponse.Declined(code));
        });
    }

    @Test
    void an_unmapped_refusal_code_is_logged_with_the_code_only(CapturedOutput output) {
        stub.respondWith(200, "{\"status\":\"refused\",\"refusal_code\":4711,\"message\":\"echo " + EMAIL + "\"}");

        assertThat(connector.refund(CONTRACT, new PspReference("pay_1"), AMOUNT, "k:refund:r"))
                .isEqualTo(new PspResponse.Declined(AcquirerBPspConnector.UNSPECIFIED_REFUSAL));
        assertThat(output).contains("Acquirer B refusal code 4711 is not mapped: stored as psp_refused")
                .doesNotContain(EMAIL);
        stub.respondWith(200, "{\"status\":\"refused\",\"refusal_code\":101}");
        connector.refund(CONTRACT, new PspReference("pay_1"), AMOUNT, "k:refund:r");
        assertThat(output).as("mapped codes are not logged").doesNotContain("refusal code 101");
    }

    @Test
    void a_received_refund_is_unavailable_never_approved_and_its_replay_gets_the_settled_result_once() {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        connector.capture(CONTRACT, auth.reference(), AMOUNT, paymentId + ":capture:4990");
        stub.answerRefundsReceived(true);
        String key = paymentId + ":refund:rk-async";

        PspResponse first = connector.refund(CONTRACT, auth.reference(), AMOUNT, key);

        assertThat(first).as("outcome later: the claim stays, the circuit is not touched")
                .isEqualTo(new PspResponse.Unavailable(AcquirerBPspConnector.RECEIVED, null, false));
        assertThat(connector.refund(CONTRACT, auth.reference(), AMOUNT, key)).as("still received")
                .isEqualTo(first);
        assertThat(stub.refundedMinor(auth.reference().value())).isZero();

        stub.settleReceived();
        PspResponse replay = connector.refund(CONTRACT, auth.reference(), AMOUNT, key);

        assertThat(replay).isInstanceOf(PspResponse.Approved.class);
        assertThat(stub.refundedMinor(auth.reference().value())).as("paid back once").isEqualTo(49_90);
    }

    @Test
    void a_received_capture_is_unavailable_too() {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        stub.answerCapturesReceived(true);

        assertThat(connector.capture(CONTRACT, auth.reference(), AMOUNT, paymentId + ":capture:4990"))
                .isEqualTo(new PspResponse.Unavailable(AcquirerBPspConnector.RECEIVED));
    }

    // ------------------------------------------------------------------ lookup

    @Test
    void lookup_of_an_authorization_searches_the_payment_by_merchant_reference_on_its_account() {
        PaymentId paymentId = PaymentId.newId();
        var approved = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        PaymentId refused = PaymentId.newId();
        connector.authorize(authorization(refused, AcquirerBHttpStub.REFUSED_TOKEN));
        PaymentId received = PaymentId.newId();
        connector.authorize(authorization(received, AcquirerBHttpStub.RECEIVED_TOKEN));
        stub.reset();

        assertThat(connector.lookup(CONTRACT, paymentId + ":authorize")).isEqualTo(new PspLookup.Found(approved));
        Recorded call = single();
        assertThat(call.method() + " " + call.rawPath()).isEqualTo("GET /v2/payments");
        assertThat(connector.lookup(CONTRACT, refused + ":authorize"))
                .isEqualTo(new PspLookup.Found(new PspResponse.Declined("insufficient_funds")));
        assertThat(connector.lookup(CONTRACT, received + ":authorize"))
                .isEqualTo(new PspLookup.Unavailable(AcquirerBPspConnector.RECEIVED, false));
    }

    @Test
    void lookup_not_found_only_on_an_explicit_empty_search_scoped_to_the_account() {
        PaymentId paymentId = PaymentId.newId();
        connector.authorize(authorization(paymentId, "tok_visa_4242"));
        var otherAccount = new PspContract(MERCHANT, AcquirerBPspConnector.PSP_CODE, "acqb-acct-2");

        assertThat(connector.lookup(CONTRACT, PaymentId.newId() + ":authorize")).isInstanceOf(PspLookup.NotFound.class);
        assertThat(connector.lookup(otherAccount, paymentId + ":authorize")).isInstanceOf(PspLookup.NotFound.class);
        assertThat(connector.lookup(otherAccount, paymentId + ":refund:rk")).as("no payment there: no refund either")
                .isInstanceOf(PspLookup.NotFound.class);

        for (String body : new String[]{null, "<html>Not Found</html>", "{\"error\":\"no_route\"}"}) {
            stub.respondWith(404, body);
            assertThat(connector.lookup(CONTRACT, paymentId + ":authorize")).as("bare 404 proves nothing")
                    .isEqualTo(new PspLookup.Unavailable("psp_http_404", false));
        }
        stub.respondWith(200, "{\"data\":[{\"id\":\"pay_a\",\"status\":\"authorized\"},"
                + "{\"id\":\"pay_b\",\"status\":\"authorized\"}]}");
        assertThat(connector.lookup(CONTRACT, paymentId + ":authorize"))
                .isEqualTo(new PspLookup.Unavailable("psp_ambiguous_lookup", false));
        stub.respondWith(200, "{\"status\":\"authorized\",\"id\":\"pay_a\"}");
        assertThat(connector.lookup(CONTRACT, paymentId + ":authorize")).as("no data list")
                .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
    }

    @Test
    void lookup_of_a_follow_up_reads_the_operation_of_the_payment_by_idempotency_key() {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        connector.capture(CONTRACT, auth.reference(), AMOUNT, paymentId + ":capture:4990");
        stub.answerRefundsReceived(true);
        String refundKey = paymentId + ":refund:rk-2";
        connector.refund(CONTRACT, auth.reference(), Money.of(5_00, "EUR"), refundKey);
        stub.reset();

        assertThat(connector.lookup(CONTRACT, paymentId + ":capture:4990"))
                .isInstanceOfSatisfying(PspLookup.Found.class, f -> assertThat(f.outcome())
                        .isInstanceOf(PspResponse.Approved.class));
        assertThat(stub.requests()).extracting(c -> c.method() + " " + c.rawPath())
                .containsExactly("GET /v2/payments", "GET /v2/payments/" + auth.reference().value() + "/operations");
        assertThat(connector.lookup(CONTRACT, refundKey)).as("received: known, no final outcome")
                .isEqualTo(new PspLookup.Unavailable(AcquirerBPspConnector.RECEIVED, false));
        assertThat(connector.lookup(CONTRACT, paymentId + ":refund:never-sent")).isInstanceOf(PspLookup.NotFound.class);

        stub.settleReceived();
        assertThat(connector.lookup(CONTRACT, refundKey))
                .isInstanceOfSatisfying(PspLookup.Found.class, f -> assertThat(f.outcome())
                        .isInstanceOf(PspResponse.Approved.class));
        assertThat(stub.refundedMinor(auth.reference().value())).isEqualTo(5_00);
    }

    @Test
    void lookup_never_resolves_a_payment_with_another_payments_search_result() {
        PaymentId other = PaymentId.newId();
        connector.authorize(authorization(other, "tok_visa_4242")); // a real payment of the same account
        PaymentId refused = PaymentId.newId();
        connector.authorize(authorization(refused, AcquirerBHttpStub.REFUSED_TOKEN));
        stub.ignoreSearchFilter(true);

        for (PaymentId asked : new PaymentId[]{PaymentId.newId(), refused}) {
            assertThat(connector.lookup(CONTRACT, asked + ":authorize")).as("answer about another payment")
                    .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
            assertThat(connector.lookup(CONTRACT, asked + ":refund:rk")).as("never NotFound either")
                    .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
        }
        stub.ignoreSearchFilter(false);
        stub.respondWith(200, "{\"data\":[{\"id\":\"pay_a\",\"status\":\"authorized\"}]}");
        assertThat(connector.lookup(CONTRACT, other + ":authorize")).as("no merchant_reference: not trusted")
                .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
    }

    @Test
    void lookup_rejects_an_operation_of_another_type_or_key() {
        PaymentId paymentId = PaymentId.newId();
        connector.authorize(authorization(paymentId, "tok_visa_4242"));
        String refundKey = paymentId + ":refund:rk-3";
        Map<String, String> answers = Map.of(
                "captures", refundKey,                     // a capture under the refund's key
                "reversals", refundKey,
                "refunds", paymentId + ":refund:other");   // the right type, another operation's key
        answers.forEach((type, key) -> {
            stub.answerOperationsSearchWith(200, "{\"data\":[{\"id\":\"op_1\",\"type\":\"" + type
                    + "\",\"idempotency_key\":\"" + key + "\",\"status\":\"succeeded\"}]}");
            assertThat(connector.lookup(CONTRACT, refundKey)).as(type + " / " + key)
                    .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
        });
        stub.answerOperationsSearchWith(200, "{\"data\":[{\"id\":\"op_1\",\"status\":\"succeeded\"}]}");
        assertThat(connector.lookup(CONTRACT, refundKey)).as("no type: not trusted")
                .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));

        stub.answerOperationsSearchWith(200, "{\"data\":[{\"id\":\"op_1\",\"type\":\"refunds\",\"idempotency_key\":\""
                + refundKey + "\",\"status\":\"succeeded\"}]}");
        assertThat(connector.lookup(CONTRACT, refundKey)).as("matching type and key")
                .isEqualTo(new PspLookup.Found(new PspResponse.Approved(new PspReference("op_1"))));
        assertThat(connector.lookup(CONTRACT, paymentId + ":void")).as("a refund answered for a void key")
                .isEqualTo(new PspLookup.Unavailable("psp_bad_response", false));
    }

    @Test
    void a_failing_operations_search_alone_is_unavailable_never_not_found() {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        String refundKey = paymentId + ":refund:rk-4";
        connector.refund(CONTRACT, auth.reference(), Money.of(1_00, "EUR"), refundKey);

        stub.answerOperationsSearchWith(503, "{\"data\":[]}");
        assertThat(connector.lookup(CONTRACT, refundKey)).as("payment search fine, operations search down")
                .isEqualTo(new PspLookup.Unavailable("psp_http_503", true));
        stub.answerOperationsSearchWith(404, "{\"error\":\"no_such_payment\"}");
        assertThat(connector.lookup(CONTRACT, refundKey)).as("account mismatch on the operations search")
                .isEqualTo(new PspLookup.Unavailable("psp_http_404", false));
        // Same 404 for real: the payment search is scoped right, the operations search answers on another account.
        stub.answerOperationsSearchWith(null, null);
        assertThat(connector.lookup(CONTRACT, refundKey)).isInstanceOf(PspLookup.Found.class);
    }

    @Test
    void lookup_of_a_key_without_payment_id_is_unavailable_and_sends_nothing() {
        String upper = PaymentId.newId().toString().toUpperCase(java.util.Locale.ROOT);
        for (String key : new String[]{"k:authorize", "not-a-uuid-at-all-but-36-chars-long!:x", "", "no-colon",
                "1-1-1-1-1:authorize", "1-1-1-1-1:refund:rk", upper + ":authorize", upper + ":refund:rk",
                PaymentId.newId() + ":unknown:1",
                PaymentId.newId() + ":"}) {
            assertThat(connector.lookup(CONTRACT, key)).as(key)
                    .isEqualTo(new PspLookup.Unavailable("unsupported_lookup_key", false));
        }
        assertThat(stub.requests()).isEmpty();
    }

    // ------------------------------------------------------------------ outcome unknown -> Unavailable

    @Test
    void server_errors_and_throttling_are_psp_faults() {
        for (int status : new int[]{500, 502, 503, 504, 429}) {
            stub.respondWith(status, "{\"status\":\"refused\",\"refusal_code\":101}");

            assertThat(connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242")))
                    .as("HTTP %d", status).isEqualTo(PspResponse.Unavailable.pspFault("psp_http_" + status));
            assertThat(connector.lookup(CONTRACT, PaymentId.newId() + ":authorize"))
                    .isEqualTo(new PspLookup.Unavailable("psp_http_" + status, true));
        }
    }

    @Test
    void client_errors_and_redirects_are_unavailable_without_fault_and_log_the_status_only(CapturedOutput output) {
        for (int status : new int[]{400, 401, 403, 404, 409, 422, 302}) {
            stub.respondWith(status, "{\"status\":\"succeeded\",\"id\":\"op_x\",\"detail\":\"invalid_field_marker\"}");

            assertThat(connector.refund(CONTRACT, new PspReference("pay_1"), AMOUNT, "k:refund:r"))
                    .as("HTTP %d", status).isEqualTo(new PspResponse.Unavailable("psp_http_" + status));
        }
        assertThat(output).contains("Acquirer B refund rejected the request with HTTP 400")
                .doesNotContain("invalid_field_marker", "op_x");
    }

    @Test
    void malformed_incomplete_or_unknown_answers_are_unavailable_without_fault() {
        Map<String, String> expected = Map.of(
                "{not json", "psp_bad_response",
                "", "psp_bad_response",
                "[]", "psp_bad_response",
                "{\"id\":\"op_1\"}", "psp_bad_response",
                "{\"status\":\"succeeded\"}", "psp_bad_response",
                "{\"status\":\"succeeded\",\"id\":\"op with space\"}", "psp_bad_response",
                "{\"status\":\"succeeded\",\"id\":\"" + "r".repeat(70_000) + "\"}", "psp_bad_response",
                "{\"status\":\"Succeeded!\",\"id\":\"op_1\"}", "psp_bad_response",
                "{\"status\":\"processing\",\"id\":\"op_1\"}", "psp_no_final_outcome",
                "{\"status\":\"authorized\",\"id\":\"op_1\"}", "psp_no_final_outcome");
        expected.forEach((body, reason) -> {
            stub.respondWith(200, body);
            assertThat(connector.capture(CONTRACT, new PspReference("pay_1"), AMOUNT, "k:capture:1"))
                    .as(body.length() > 40 ? body.substring(0, 40) : body)
                    .isEqualTo(new PspResponse.Unavailable(reason));
        });
        for (String id : new String[]{".", "..", ".x", "-x", ":x", "_x"}) {
            stub.respondWith(200, "{\"status\":\"succeeded\",\"id\":\"" + id + "\"}");
            assertThat(connector.capture(CONTRACT, new PspReference("pay_1"), AMOUNT, "k:capture:1"))
                    .as("PSP id %s: a dot segment once put in a URL path", id)
                    .isEqualTo(new PspResponse.Unavailable("psp_bad_response"));
        }
        stub.respondWith(201, "{\"status\":\"succeeded\",\"id\":\"cap_A-1.b:2\"}");
        assertThat(connector.capture(CONTRACT, new PspReference("pay_1"), AMOUNT, "k:capture:1"))
                .isEqualTo(new PspResponse.Approved(new PspReference("cap_A-1.b:2")));
    }

    @Test
    void read_timeout_after_processing_is_a_psp_fault_and_the_replay_gets_the_memoized_refund() {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        String key = paymentId + ":refund:rk-9";
        stub.delayAfterProcessing(READ_TIMEOUT.multipliedBy(3));

        assertThat(connector.refund(CONTRACT, auth.reference(), Money.of(10_00, "EUR"), key))
                .isEqualTo(PspResponse.Unavailable.pspFault("psp_timeout"));
        assertThat(stub.refundedMinor(auth.reference().value())).as("processed, answer lost").isEqualTo(10_00);

        stub.delayAfterProcessing(Duration.ZERO);
        assertThat(connector.refund(CONTRACT, auth.reference(), Money.of(10_00, "EUR"), key))
                .isInstanceOf(PspResponse.Approved.class);
        assertThat(stub.refundedMinor(auth.reference().value())).as("not twice").isEqualTo(10_00);
    }

    @Test
    void body_stalling_after_the_headers_is_a_timeout(CapturedOutput output) {
        stub.stallBodyAfterHeaders(READ_TIMEOUT.multipliedBy(3));

        assertThat(connector.lookup(CONTRACT, PaymentId.newId() + ":authorize"))
                .isEqualTo(new PspLookup.Unavailable("psp_timeout", true));
        assertThat(output).contains("Acquirer B lookup failed: timeout");
    }

    @Test
    void connection_refused_is_a_psp_fault() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try (var unreachable = client("http://127.0.0.1:" + closedPort, SECRET, Clock.systemUTC())) {
            var offline = new AcquirerBPspConnector(cipher, appJson, unreachable);

            assertThat(offline.authorize(authorization(PaymentId.newId(), "tok_visa_4242")))
                    .isEqualTo(PspResponse.Unavailable.pspFault("psp_unreachable"));
            assertThat(offline.lookup(CONTRACT, PaymentId.newId() + ":authorize"))
                    .isEqualTo(new PspLookup.Unavailable("psp_unreachable", true));
        }
    }

    @Test
    void jvm_wide_proxy_settings_are_ignored() throws IOException {
        int deadProxyPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadProxyPort = socket.getLocalPort();
        }
        ProxySelector previous = ProxySelector.getDefault();
        ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("127.0.0.1", deadProxyPort)));
        try (var direct = client(stub.baseUrl(), SECRET, Clock.systemUTC())) {
            assertThat(new AcquirerBPspConnector(cipher, appJson, direct)
                    .lookup(CONTRACT, PaymentId.newId() + ":authorize")).isInstanceOf(PspLookup.NotFound.class);
        } finally {
            ProxySelector.setDefault(previous);
        }
    }

    // ------------------------------------------------------------------ logs

    @Test
    void logs_never_carry_bodies_shopper_data_the_secret_or_psp_ids(CapturedOutput output) {
        PaymentId paymentId = PaymentId.newId();
        var auth = (PspResponse.Approved) connector.authorize(authorization(paymentId, "tok_visa_4242"));
        connector.capture(CONTRACT, auth.reference(), AMOUNT, paymentId + ":capture:4990");
        connector.lookup(CONTRACT, paymentId + ":capture:4990");
        stub.respondWith(400, "{\"error\":\"echo " + EMAIL + "\"}");
        connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242"));
        stub.respondWith(500, "{\"error\":\"echo " + EMAIL + "\"}");
        connector.refund(CONTRACT, auth.reference(), AMOUNT, "k:refund:r");
        stub.respondWith(200, "{bad json " + EMAIL);
        connector.voidAuthorization(CONTRACT, auth.reference(), "k:void");
        stub.reset();
        stub.delayAfterProcessing(READ_TIMEOUT.multipliedBy(3));
        connector.authorize(authorization(PaymentId.newId(), "tok_visa_4242"));

        assertThat(output).contains("HTTP 400", "HTTP 500", "timeout")
                .doesNotContain(EMAIL, "Jane", "Doe", "ORD-42", SECRET, "tok_visa_4242", "acqb-acct-1",
                        auth.reference().value(), "\"status\"", "v1=");
    }

    // ------------------------------------------------------------------ helpers

    private static AcquirerBHttpClient client(String baseUrl, String secret, Clock clock) {
        return new AcquirerBHttpClient(URI.create(baseUrl), Duration.ofSeconds(1), READ_TIMEOUT,
                secret.getBytes(StandardCharsets.UTF_8), clock);
    }

    /** Sends a recorded POST again, byte for byte, with its signature headers and the given Idempotency-Key. */
    private int resend(Recorded call, String idempotencyKey) throws Exception {
        String target = call.rawQuery() == null ? call.rawPath() : call.rawPath() + "?" + call.rawQuery();
        try (HttpClient raw = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(stub.baseUrl() + target))
                    .header("Content-Type", "application/json")
                    .header("X-AcqB-Timestamp", call.header("X-AcqB-Timestamp"))
                    .header("X-AcqB-Signature", call.header("X-AcqB-Signature"))
                    .header("Idempotency-Key", idempotencyKey)
                    .POST(HttpRequest.BodyPublishers.ofString(call.body(), StandardCharsets.UTF_8))
                    .build();
            return raw.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private Recorded single() {
        assertThat(stub.requests()).hasSize(1);
        return stub.requests().getFirst();
    }

    private static String hmac(String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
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
