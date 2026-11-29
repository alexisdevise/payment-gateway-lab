package com.alexis.payment.adapter.out.psp;

import com.alexis.payment.domain.model.EncryptedPayload;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import com.alexis.payment.domain.port.out.PspAdapterPort.AuthorizationRequest;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspLookup;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Meter names, tags and values, checked on a real Prometheus registry (the names a dashboard queries). */
class MeteredPspAdapterTest {

    private static final PspContract CONTRACT = new PspContract(new MerchantId("merchant-demo"), "SANDBOX", "acct");
    private static final PspReference AUTH = new PspReference("auth_1");

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final ScriptedPort psp = new ScriptedPort();
    private final MeteredPspAdapter metered = new MeteredPspAdapter(psp, registry);

    @Test
    void every_call_is_timed_by_psp_operation_and_outcome() {
        psp.answer = () -> new PspResponse.Approved(new PspReference("ref"));
        metered.authorize(request(25_00));
        metered.capture(CONTRACT, AUTH, eur(25_00), "k1");
        psp.answer = () -> new PspResponse.Declined("card_declined");
        metered.refund(CONTRACT, AUTH, eur(5_00), "k2");
        psp.answer = () -> new PspResponse.Unavailable("timeout");
        metered.voidAuthorization(CONTRACT, AUTH, "k3");

        assertThat(count("authorize", "approved")).isEqualTo(1);
        assertThat(count("capture", "approved")).isEqualTo(1);
        assertThat(count("refund", "declined")).isEqualTo(1);
        assertThat(count("void", "unavailable")).isEqualTo(1);
        assertThat(registry.scrape())
                .contains("payment_psp_requests_seconds_count{")
                .as("histogram for latency percentiles").contains("payment_psp_requests_seconds_bucket{")
                .as("never the PSP reason code as a tag").doesNotContain("card_declined");
    }

    @Test
    void approved_amounts_are_counted_by_operation_and_currency_only_when_approved() {
        psp.answer = () -> new PspResponse.Approved(new PspReference("ref"));
        metered.authorize(request(25_00));
        metered.capture(CONTRACT, AUTH, eur(20_00), "k1");
        metered.refund(CONTRACT, AUTH, eur(5_00), "k2");
        metered.voidAuthorization(CONTRACT, AUTH, "k3");
        psp.answer = () -> new PspResponse.Declined("refund_rejected");
        metered.refund(CONTRACT, AUTH, eur(7_00), "k4");

        assertThat(amount("authorize")).isEqualTo(25_00);
        assertThat(amount("capture")).isEqualTo(20_00);
        assertThat(amount("refund")).as("declined refund not counted").isEqualTo(5_00);
        assertThat(registry.find(MeteredPspAdapter.APPROVED_AMOUNT).tag("operation", "void").counter()).isNull();
        assertThat(registry.scrape()).contains("payment_psp_approved_amount_minor_total{");
    }

    @Test
    void a_payload_rejected_by_the_connector_has_its_own_outcome() {
        psp.answer = () -> new PspResponse.Declined(PspConnector.INVALID_CONSUMER_PAYLOAD);

        metered.authorize(request(10_00));

        assertThat(count("authorize", "invalid_payload")).isEqualTo(1);
        assertThat(count("authorize", "declined")).isZero();
    }

    @Test
    void an_exception_is_timed_as_error_and_rethrown() {
        psp.answer = () -> {
            throw new IllegalStateException("No connector deployed");
        };

        assertThatThrownBy(() -> metered.capture(CONTRACT, AUTH, eur(1_00), "k1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count("capture", "error")).isEqualTo(1);
    }

    @Test
    void lookups_are_timed_by_their_own_outcomes() {
        psp.lookup = new PspLookup.Found(new PspResponse.Approved(new PspReference("ref")));
        metered.lookup(CONTRACT, "k1");
        psp.lookup = new PspLookup.NotFound();
        metered.lookup(CONTRACT, "k2");
        psp.lookup = new PspLookup.Unsupported();
        metered.lookup(CONTRACT, "k3");

        assertThat(count("lookup", "found")).isEqualTo(1);
        assertThat(count("lookup", "not_found")).isEqualTo(1);
        assertThat(count("lookup", "unsupported")).isEqualTo(1);
        assertThat(registry.find(MeteredPspAdapter.APPROVED_AMOUNT).counters()).as("a lookup moves no money").isEmpty();
    }

    private long count(String operation, String outcome) {
        var timer = registry.find(MeteredPspAdapter.REQUESTS)
                .tags("psp", "SANDBOX", "operation", operation, "outcome", outcome).timer();
        return timer == null ? 0 : timer.count();
    }

    private double amount(String operation) {
        return registry.get(MeteredPspAdapter.APPROVED_AMOUNT)
                .tags("psp", "SANDBOX", "operation", operation, "currency", "EUR").counter().count();
    }

    private static Money eur(long minor) {
        return Money.of(minor, "EUR");
    }

    private static AuthorizationRequest request(long amount) {
        return new AuthorizationRequest(CONTRACT, new PaymentId(UUID.randomUUID()), CONTRACT.merchantId(),
                new IdempotencyKey("order-0001"), eur(amount), new PspToken("tok_visa_4242"),
                new EncryptedPayload(new byte[64], "k1"));
    }

    private static final class ScriptedPort implements PspAdapterPort {
        Supplier<PspResponse> answer;
        PspLookup lookup;

        @Override
        public PspResponse authorize(AuthorizationRequest request) {
            return answer.get();
        }

        @Override
        public PspResponse capture(PspContract contract, PspReference authorization, Money amount, String key) {
            return answer.get();
        }

        @Override
        public PspResponse voidAuthorization(PspContract contract, PspReference authorization, String key) {
            return answer.get();
        }

        @Override
        public PspResponse refund(PspContract contract, PspReference authorization, Money amount, String key) {
            return answer.get();
        }

        @Override
        public PspLookup lookup(PspContract contract, String key) {
            return lookup;
        }
    }
}
