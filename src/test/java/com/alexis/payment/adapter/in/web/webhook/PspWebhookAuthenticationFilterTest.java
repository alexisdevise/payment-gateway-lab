package com.alexis.payment.adapter.in.web.webhook;

import com.alexis.payment.adapter.in.web.security.ApiSecurityProblemHandler;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookAuthenticationFilter.VerifiedWebhook;
import com.alexis.payment.adapter.in.web.webhook.acquirerb.AcquirerBWebhookVerifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The webhook filter refuses a delivery whose signature header is missing, malformed or stale WITHOUT reading its
 * body (slow-body DoS, docs/adr/0008): the request's input stream fails the test if it is ever touched.
 */
class PspWebhookAuthenticationFilterTest {

    private static final String SECRET = "acqb-test-webhook-secret-0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final String PATH = "/api/v1/psp/acquirer_b/webhooks";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final PspWebhooks webhooks = new PspWebhooks(List.of(new AcquirerBWebhookVerifier(
            List.of(SECRET.getBytes(StandardCharsets.US_ASCII)), Duration.ofMinutes(5), 64 * 1024,
            Clock.fixed(NOW, ZoneOffset.UTC), JsonMapper.builder().build())));
    private final PspWebhookAuthenticationFilter filter = new PspWebhookAuthenticationFilter(webhooks,
            new PspWebhookMetrics(registry, webhooks), new ApiSecurityProblemHandler(JsonMapper.builder().build()));

    @ParameterizedTest
    @ValueSource(strings = {"", "garbage", "t=1764496800", "t=1764496800,v1=zz", "STALE"})
    void a_bad_or_stale_header_is_refused_before_the_body_is_read(String header) throws Exception {
        MockHttpServletRequest request = new UnreadableBodyRequest();
        if (header.equals("STALE")) {
            request.addHeader(AcquirerBWebhookVerifier.SIGNATURE_HEADER,
                    sign("{}", NOW.minus(Duration.ofMinutes(10))));
        } else if (!header.isEmpty()) {
            request.addHeader(AcquirerBWebhookVerifier.SIGNATURE_HEADER, header);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).as("never passed on").isNull();
        String reason = header.isEmpty() ? "missing_signature"
                : header.equals("STALE") ? "stale_timestamp" : "invalid_signature";
        assertThat(registry.get(PspWebhookMetrics.REJECTIONS).tags("psp", "acquirer_b", "reason", reason)
                .counter().count()).isEqualTo(1);
    }

    @Test
    void a_well_formed_fresh_header_lets_the_body_be_read_and_checked() throws Exception {
        String body = "{\"event_id\":\"evt_1\"}";
        MockHttpServletRequest request = post();
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.addHeader(AcquirerBWebhookVerifier.SIGNATURE_HEADER, sign(body, NOW));
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("authenticated, passed on").isNotNull();
        assertThat(request.getAttribute(PspWebhookAuthenticationFilter.VERIFIED_BODY)).isInstanceOfSatisfying(
                VerifiedWebhook.class, v -> assertThat(new String(v.body(), StandardCharsets.UTF_8)).isEqualTo(body));
    }

    private static MockHttpServletRequest post() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.setContentType("application/json");
        return request;
    }

    /** POST to the webhook path whose body must never be read. */
    private static final class UnreadableBodyRequest extends MockHttpServletRequest {
        UnreadableBodyRequest() {
            super("POST", PATH);
            setContentType("application/json");
        }

        @Override
        public ServletInputStream getInputStream() {
            throw new AssertionError("body read before the signature header was checked");
        }
    }

    private static String sign(String body, Instant at) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            String t = Long.toString(at.getEpochSecond());
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(
                    mac.doFinal((t + "\n" + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
