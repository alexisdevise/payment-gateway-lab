package com.alexis.payment.adapter.in.web.webhook.acquirerb;

import com.alexis.payment.adapter.in.web.webhook.MalformedWebhookException;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookVerifier.SignatureCheck;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.PspEvent;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AcquirerBWebhookVerifierTest {

    static final String SECRET = "acqb-test-webhook-secret-0123456789abcdef";
    static final String PREVIOUS_SECRET = "acqb-test-webhook-previous-secret-0123456789";
    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final String PAYMENT_ID = "6f1c2d3e-4a5b-4c6d-8e9f-0a1b2c3d4e5f";
    private static final byte[] BODY = event("authorization", "approved", PAYMENT_ID + ":authorize", 4990)
            .getBytes(StandardCharsets.UTF_8);

    private final AcquirerBWebhookVerifier verifier = verifier(List.of(SECRET, PREVIOUS_SECRET));

    // ------------------------------------------------------------------ signature

    @Test
    void a_body_signed_with_the_current_secret_is_valid() {
        assertThat(verifier.verify(header(SECRET, NOW.getEpochSecond(), BODY), BODY)).isEqualTo(SignatureCheck.VALID);
    }

    @Test
    void the_previous_secret_is_still_accepted_during_a_rotation() {
        assertThat(verifier.verify(header(PREVIOUS_SECRET, NOW.getEpochSecond(), BODY), BODY))
                .isEqualTo(SignatureCheck.VALID);
        // Several v1 (the acquirer signs with each of its active secrets): one match is enough.
        String both = "t=" + NOW.getEpochSecond() + ",v1=" + "0".repeat(64) + ",v1="
                + hex(SECRET, NOW.getEpochSecond(), BODY);
        assertThat(verifier.verify(both, BODY)).isEqualTo(SignatureCheck.VALID);
        // Once removed from the configuration, it is refused.
        assertThat(verifier(List.of(SECRET)).verify(header(PREVIOUS_SECRET, NOW.getEpochSecond(), BODY), BODY))
                .isEqualTo(SignatureCheck.INVALID);
    }

    @Test
    void a_wrong_secret_is_invalid() {
        assertThat(verifier.verify(header("some-other-secret-0123456789abcdefghij", NOW.getEpochSecond(), BODY), BODY))
                .isEqualTo(SignatureCheck.INVALID);
    }

    @Test
    void a_tampered_body_or_timestamp_is_invalid() {
        String header = header(SECRET, NOW.getEpochSecond(), BODY);
        byte[] tampered = BODY.clone();
        tampered[tampered.length - 2] ^= 1;

        assertThat(verifier.verify(header, tampered)).isEqualTo(SignatureCheck.INVALID);
        assertThat(verifier.verify(header, Arrays.copyOf(BODY, BODY.length + 1))).isEqualTo(SignatureCheck.INVALID);
        // Same signature, other timestamp (still in the window): the timestamp is signed.
        String moved = header.replace("t=" + NOW.getEpochSecond(), "t=" + (NOW.getEpochSecond() - 1));
        assertThat(verifier.verify(moved, BODY)).isEqualTo(SignatureCheck.INVALID);
    }

    @Test
    void a_timestamp_outside_the_window_is_stale_in_both_directions_even_correctly_signed() {
        long tolerance = Duration.ofMinutes(5).toSeconds();
        for (long t : new long[]{NOW.getEpochSecond() - tolerance - 1, NOW.getEpochSecond() + tolerance + 1, 0}) {
            assertThat(verifier.verify(header(SECRET, t, BODY), BODY)).as("t=%d", t).isEqualTo(SignatureCheck.STALE);
        }
        for (long t : new long[]{NOW.getEpochSecond() - tolerance, NOW.getEpochSecond() + tolerance}) {
            assertThat(verifier.verify(header(SECRET, t, BODY), BODY)).as("edge t=%d", t)
                    .isEqualTo(SignatureCheck.VALID);
        }
    }

    @Test
    void a_missing_header_is_missing() {
        assertThat(verifier.verify(null, BODY)).isEqualTo(SignatureCheck.MISSING);
        assertThat(verifier.verify("", BODY)).isEqualTo(SignatureCheck.MISSING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"garbage", "t=,v1=", "v1=%SIG%", "t=%T%", "t=%T%,v1=%SIG%,t=%T%", "t=%T% ,v1=%SIG%",
            "t=%T%,v1=%SIG%,v2=%SIG%", "t=%T%,v1=%SIG_UPPER%", "t=%T%,v1=%SIG%0", "t=-1,v1=%SIG%",
            "t=1234567890123,v1=%SIG%", "t=%T%,v1=%SIG%,v1=%SIG%,v1=%SIG%,v1=%SIG%", "t=%T%;v1=%SIG%",
            "t=%T%,v1=%SIG%,"})
    void a_malformed_header_is_invalid(String template) {
        String signature = hex(SECRET, NOW.getEpochSecond(), BODY);
        String header = template.replace("%T%", Long.toString(NOW.getEpochSecond()))
                .replace("%SIG_UPPER%", signature.toUpperCase()).replace("%SIG%", signature);

        assertThat(verifier.verify(header, BODY)).isEqualTo(SignatureCheck.INVALID);
    }

    @Test
    void signatures_are_compared_in_constant_time() {
        JavaClasses verifierClass = new ClassFileImporter().importClasses(AcquirerBWebhookVerifier.class);
        classes().should().callMethod(MessageDigest.class, "isEqual", byte[].class, byte[].class)
                .check(verifierClass);
        noClasses().should().callMethod(Arrays.class, "equals", byte[].class, byte[].class)
                .orShould().callMethod(HexFormat.class, "formatHex", byte[].class)
                .because("the HMAC is never compared with an early-exit equals, nor turned into a String to compare")
                .check(verifierClass);
    }

    // ------------------------------------------------------------------ event

    @Test
    void every_type_and_outcome_maps_to_a_neutral_event() {
        PspEvent auth = verifier.parse(BODY);
        assertThat(auth).isEqualTo(new PspEvent("acquirer_b", "evt_1", OperationType.AUTHORIZATION, "acqb-acct-1",
                PAYMENT_ID + ":authorize", Money.of(4990, "EUR"), new PspResponse.Approved(new PspReference("pay_1")),
                Instant.parse("2026-11-30T09:59:58Z")));

        assertThat(parse(event("capture", "approved", PAYMENT_ID + ":capture:4990", 4990)).operation())
                .isEqualTo(OperationType.CAPTURE);
        assertThat(parse(event("reversal", "approved", PAYMENT_ID + ":void", 4990)).operation())
                .isEqualTo(OperationType.VOID);
        assertThat(parse(event("refund", "approved", PAYMENT_ID + ":refund:refund-0001", 100)).operation())
                .isEqualTo(OperationType.REFUND);
    }

    @Test
    void refusal_codes_map_to_our_bounded_codes() {
        assertThat(parse(event("authorization", "declined", PAYMENT_ID + ":authorize", 4990)
                .replace("\"psp_reference\":\"pay_1\",", "\"refusal_code\":101,")).outcome())
                .isEqualTo(new PspResponse.Declined("insufficient_funds"));
        assertThat(parse(event("authorization", "declined", PAYMENT_ID + ":authorize", 4990)
                .replace("\"psp_reference\":\"pay_1\",", "\"refusal_code\":999,")).outcome())
                .isEqualTo(new PspResponse.Declined("psp_refused"));
        assertThat(parse(event("authorization", "declined", PAYMENT_ID + ":authorize", 4990)).outcome())
                .as("no code").isEqualTo(new PspResponse.Declined("psp_refused"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]", "\"x\"", "{}",
            "\"type\":\"authorization\"=>\"type\":\"chargeback\"",
            "\"outcome\":\"approved\"=>\"outcome\":\"pending\"",
            "\"psp_reference\":\"pay_1\",=>",
            "\"psp_reference\":\"pay_1\"=>\"psp_reference\":\"../x\"",
            "\"value\":4990=>\"value\":49.90",
            "\"value\":4990=>\"value\":\"4990\"",
            "\"value\":4990=>\"value\":0",
            "\"value\":4990=>\"value\":-1",
            "\"value\":4990=>\"value\":99999999999999999999",
            "\"currency\":\"EUR\"=>\"currency\":\"EURO\"",
            "\"event_id\":\"evt_1\"=>\"event_id\":\"evt 1\"",
            "\"event_id\":\"evt_1\"=>\"event_id\":1",
            "\"merchant_account\":\"acqb-acct-1\"=>\"merchant_account\":\"\"",
            "\"created_at\":\"2026-11-30T09:59:58Z\"=>\"created_at\":\"yesterday\"",
            "\"merchant_reference\":\"=>\"merchant_reference\":\" "})
    void anything_unexpected_is_malformed_and_never_echoes_the_value(String change) {
        String json = event("authorization", "approved", PAYMENT_ID + ":authorize", 4990);
        String body = change.contains("=>")
                ? json.replace(change.substring(0, change.indexOf("=>")), change.substring(change.indexOf("=>") + 2))
                : change;
        assertThat(body).as("the change applied").isNotEqualTo(json);

        assertThatThrownBy(() -> parse(body)).isInstanceOf(MalformedWebhookException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("chargeback", "pending", "../x", "49.90",
                        "EURO", "evt 1", "yesterday"));
    }

    // ------------------------------------------------------------------ helpers

    private PspEvent parse(String json) {
        return verifier.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    static AcquirerBWebhookVerifier verifier(List<String> secrets) {
        return new AcquirerBWebhookVerifier(secrets.stream().map(s -> s.getBytes(StandardCharsets.US_ASCII)).toList(),
                Duration.ofMinutes(5), 64 * 1024, Clock.fixed(NOW, ZoneOffset.UTC), JsonMapper.builder().build());
    }

    static String event(String type, String outcome, String reference, long amount) {
        return """
                {"event_id":"evt_1","type":"%s","outcome":"%s","merchant_account":"acqb-acct-1",\
                "merchant_reference":"%s","psp_reference":"pay_1","amount":{"value":%d,"currency":"EUR"},\
                "created_at":"2026-11-30T09:59:58Z","extra":{"ignored":true}}""".formatted(type, outcome, reference,
                amount);
    }

    static String header(String secret, long timestamp, byte[] body) {
        return "t=" + timestamp + ",v1=" + hex(secret, timestamp, body);
    }

    /**
     * Written independently of the verifier (the documented canonical string, docs/adr/0008), so that a change of the
     * canonical string on one side only fails the tests: {@code <t> 0x0A <body>}.
     */
    static String hex(String secret, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            byte[] prefix = (timestamp + "\n").getBytes(StandardCharsets.US_ASCII);
            byte[] canonical = Arrays.copyOf(prefix, prefix.length + body.length);
            System.arraycopy(body, 0, canonical, prefix.length, body.length);
            return HexFormat.of().formatHex(mac.doFinal(canonical));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
