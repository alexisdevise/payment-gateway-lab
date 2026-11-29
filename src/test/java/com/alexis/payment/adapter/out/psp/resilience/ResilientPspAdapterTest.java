package com.alexis.payment.adapter.out.psp.resilience;

import com.alexis.payment.adapter.out.psp.MeteredPspAdapter;
import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.State;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreakerTest.MutableClock;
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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The decorator as the application sees it, inside the metrics one (Metered(Resilient(PSP)), as wired in
 * PaymentConfiguration), on a real Prometheus registry.
 */
class ResilientPspAdapterTest {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final PspContract SANDBOX = new PspContract(new MerchantId("merchant-demo"), "SANDBOX", "acct");
    private static final PspContract OTHER = new PspContract(new MerchantId("merchant-demo"), "OTHER", "acct");
    private static final PspReference AUTH = new PspReference("auth_1");

    /** Window 4, minimum 4, 50 %, 1 trial call, 1 call in flight, no wait for it. */
    private static final PspResilienceProperties SETTINGS =
            new PspResilienceProperties(true, 4, 4, 50, WAIT, 1, 1, Duration.ZERO);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-29T10:00:00Z"));
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final ScriptedPort psp = new ScriptedPort();
    private final ResilientPspAdapter resilient =
            new ResilientPspAdapter(psp, List.of("SANDBOX", "OTHER"), SETTINGS, clock, registry);
    private final PspAdapterPort adapter = new MeteredPspAdapter(resilient, registry);

    @Test
    void an_open_circuit_answers_unavailable_without_calling_the_psp() {
        openSandbox();
        int callsBefore = psp.calls.get();

        PspResponse response = adapter.authorize(request());

        assertThat(psp.calls).as("PSP not called").hasValue(callsBefore);
        assertThat(response).isEqualTo(new PspResponse.Unavailable(ResilientPspAdapter.CIRCUIT_OPEN, WAIT, false));
        assertThat(adapter.capture(SANDBOX, AUTH, eur(1_00), "k")).isInstanceOf(PspResponse.Unavailable.class);
        assertThat(psp.calls).hasValue(callsBefore);
        assertThat(count("authorize", "circuit_open")).isEqualTo(1);
        assertThat(count("authorize", "unavailable")).as("the 4 real failures only").isEqualTo(4);
    }

    @Test
    void declines_and_invalid_payloads_are_answers_not_failures() {
        psp.answer = () -> new PspResponse.Declined("card_declined");
        for (int i = 0; i < 4; i++) {
            adapter.authorize(request());
        }
        psp.answer = () -> new PspResponse.Declined(PspConnector.INVALID_CONSUMER_PAYLOAD);
        for (int i = 0; i < 4; i++) {
            adapter.authorize(request());
        }

        assertThat(resilient.state("SANDBOX")).contains(State.CLOSED);
        assertThat(psp.calls).hasValue(8);
    }

    @Test
    void answers_a_caller_can_provoke_never_open_the_circuit_for_everyone() {
        // 3xx / 4xx, unreadable body, pending status: Unavailable without pspFault (HttpSandboxPspApi, connector).
        psp.answer = () -> new PspResponse.Unavailable("psp_http_400");
        for (int i = 0; i < 20; i++) {
            assertThat(adapter.authorize(request())).isEqualTo(new PspResponse.Unavailable("psp_http_400"));
        }
        psp.lookup = () -> new PspLookup.Unavailable("psp_no_final_outcome");
        for (int i = 0; i < 20; i++) {
            adapter.lookup(SANDBOX, "k");
        }

        assertThat(resilient.state("SANDBOX")).contains(State.CLOSED);
        assertThat(psp.calls).as("every call sent").hasValue(40);
    }

    @Test
    void psp_faults_open_the_circuit_even_mixed_with_neutral_answers() {
        psp.answer = () -> new PspResponse.Unavailable("psp_http_404");
        adapter.authorize(request());
        adapter.authorize(request());
        psp.answer = () -> PspResponse.Unavailable.pspFault("psp_http_503");
        for (int i = 0; i < 3; i++) {
            adapter.authorize(request());
        }
        assertThat(resilient.state("SANDBOX")).as("neutral answers are not in the window: 3 calls < 4")
                .contains(State.CLOSED);

        adapter.authorize(request());
        assertThat(resilient.state("SANDBOX")).contains(State.OPEN);
    }

    @Test
    void neither_neutral_answers_nor_invalid_payloads_consume_half_open_trials() {
        openSandbox(); // 1 trial call allowed
        clock.advance(WAIT);

        psp.answer = () -> new PspResponse.Declined(PspConnector.INVALID_CONSUMER_PAYLOAD);
        adapter.authorize(request());
        psp.answer = () -> new PspResponse.Unavailable("psp_http_422");
        adapter.authorize(request());
        assertThat(resilient.state("SANDBOX")).as("trial slot handed back each time").contains(State.HALF_OPEN);

        psp.answer = () -> new PspResponse.Approved(new PspReference("auth_7"));
        assertThat(adapter.authorize(request())).isInstanceOf(PspResponse.Approved.class);
        assertThat(resilient.state("SANDBOX")).contains(State.CLOSED);
    }

    @Test
    void a_sneaky_checked_exception_is_a_failure_and_leaks_no_permit() {
        psp.answer = () -> sneakyThrow(new java.io.IOException("boom"));
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> adapter.authorize(request())).isInstanceOf(java.io.IOException.class);
        }

        assertThat(resilient.state("SANDBOX")).contains(State.OPEN);
    }

    @Test
    void exceptions_are_failures_and_are_rethrown() {
        psp.answer = () -> {
            throw new IllegalStateException("boom");
        };
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> adapter.refund(SANDBOX, AUTH, eur(1_00), "k"))
                    .isInstanceOf(IllegalStateException.class);
        }

        assertThat(resilient.state("SANDBOX")).contains(State.OPEN);
    }

    @Test
    void after_the_wait_a_successful_trial_closes_the_circuit() {
        openSandbox();
        clock.advance(WAIT);
        psp.answer = () -> new PspResponse.Approved(new PspReference("auth_2"));

        assertThat(adapter.authorize(request())).isInstanceOf(PspResponse.Approved.class);

        assertThat(resilient.state("SANDBOX")).contains(State.CLOSED);
        assertThat(registry.scrape())
                .contains("payment_psp_circuit_state{psp=\"SANDBOX\"} 0.0")
                .contains("payment_psp_circuit_transitions_total{from=\"closed\",psp=\"SANDBOX\",to=\"open\"} 1.0")
                .contains("payment_psp_circuit_transitions_total{from=\"open\",psp=\"SANDBOX\",to=\"half_open\"} 1.0")
                .contains("payment_psp_circuit_transitions_total{from=\"half_open\",psp=\"SANDBOX\",to=\"closed\"} 1.0");
    }

    @Test
    void the_state_gauge_and_transitions_are_published_per_psp() {
        assertThat(registry.scrape()).as("gauges from startup, one per PSP")
                .contains("payment_psp_circuit_state{psp=\"SANDBOX\"} 0.0")
                .contains("payment_psp_circuit_state{psp=\"OTHER\"} 0.0");

        openSandbox();

        assertThat(registry.scrape())
                .contains("payment_psp_circuit_state{psp=\"SANDBOX\"} 2.0")
                .contains("payment_psp_circuit_state{psp=\"OTHER\"} 0.0")
                .as("no payment id or reason as a tag").doesNotContain("psp_http_503");
    }

    @Test
    void every_transition_counter_exists_from_startup() {
        assertThat(registry.scrape())
                .contains("payment_psp_circuit_transitions_total{from=\"closed\",psp=\"SANDBOX\",to=\"open\"} 0.0")
                .contains("payment_psp_circuit_transitions_total{from=\"open\",psp=\"SANDBOX\",to=\"half_open\"} 0.0")
                .contains("payment_psp_circuit_transitions_total{from=\"half_open\",psp=\"SANDBOX\",to=\"open\"} 0.0")
                .contains("payment_psp_circuit_transitions_total{from=\"half_open\",psp=\"SANDBOX\",to=\"closed\"} 0.0")
                .contains("payment_psp_circuit_transitions_total{from=\"closed\",psp=\"OTHER\",to=\"open\"} 0.0");
    }

    @Test
    void one_breaker_per_psp() {
        openSandbox();
        psp.answer = () -> new PspResponse.Approved(new PspReference("auth_3"));

        assertThat(adapter.authorize(new AuthorizationRequest(OTHER, new PaymentId(UUID.randomUUID()),
                OTHER.merchantId(), new IdempotencyKey("order-0002"), eur(5_00), new PspToken("tok_visa_4242"),
                new EncryptedPayload(new byte[64], "k1")))).isInstanceOf(PspResponse.Approved.class);
        assertThat(resilient.state("OTHER")).contains(State.CLOSED);
    }

    @Test
    void a_code_without_connector_goes_straight_to_the_delegate() {
        PspContract unknown = new PspContract(new MerchantId("merchant-demo"), "UNKNOWN", "acct");
        psp.answer = () -> PspResponse.Unavailable.pspFault("psp_http_503");
        for (int i = 0; i < 10; i++) {
            adapter.voidAuthorization(unknown, AUTH, "k");
        }

        assertThat(psp.calls).hasValue(10);
        assertThat(resilient.state("UNKNOWN")).isEmpty();
        assertThat(registry.scrape()).doesNotContain("payment_psp_circuit_state{psp=\"UNKNOWN\"}");
    }

    @Test
    void lookups_share_the_breaker_and_an_open_circuit_is_never_not_found() {
        psp.lookup = () -> new PspLookup.Unavailable("psp_timeout", true);
        for (int i = 0; i < 4; i++) {
            adapter.lookup(SANDBOX, "k");
        }
        assertThat(resilient.state("SANDBOX")).as("lookup failures count").contains(State.OPEN);
        psp.lookup = PspLookup.NotFound::new;
        int callsBefore = psp.calls.get();

        PspLookup lookup = adapter.lookup(SANDBOX, "k");

        assertThat(lookup).isEqualTo(new PspLookup.Unavailable(ResilientPspAdapter.CIRCUIT_OPEN));
        assertThat(psp.calls).hasValue(callsBefore);
        assertThat(adapter.authorize(request())).as("authorizations blocked too")
                .isInstanceOf(PspResponse.Unavailable.class);
        assertThat(count("lookup", "circuit_open")).isEqualTo(1);
    }

    @Test
    void not_found_and_unsupported_lookups_are_answers_not_failures() {
        psp.lookup = PspLookup.NotFound::new;
        for (int i = 0; i < 4; i++) {
            adapter.lookup(SANDBOX, "k");
        }
        psp.lookup = PspLookup.Unsupported::new;
        for (int i = 0; i < 4; i++) {
            adapter.lookup(SANDBOX, "k");
        }

        assertThat(resilient.state("SANDBOX")).contains(State.CLOSED);
    }

    @Test
    void a_full_bulkhead_answers_unavailable_without_calling_and_is_not_a_failure() throws Exception {
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        psp.answer = () -> {
            inFlight.countDown();
            await(finish);
            return new PspResponse.Approved(new PspReference("auth_4"));
        };
        CompletableFuture<PspResponse> slow = CompletableFuture.supplyAsync(() -> adapter.authorize(request()));
        assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();

        List<PspResponse> rejected = List.of(adapter.authorize(request()), adapter.authorize(request()),
                adapter.authorize(request()), adapter.authorize(request()));

        assertThat(rejected).containsOnly(new PspResponse.Unavailable(ResilientPspAdapter.BULKHEAD_FULL));
        assertThat(psp.calls).as("only the call in flight").hasValue(1);
        assertThat(resilient.state("SANDBOX")).as("bulkhead rejections are not failures").contains(State.CLOSED);
        assertThat(count("authorize", "bulkhead_full")).isEqualTo(4);
        finish.countDown();
        assertThat(slow.get(5, TimeUnit.SECONDS)).isInstanceOf(PspResponse.Approved.class);
        assertThat(adapter.authorize(request())).as("slot released").isInstanceOf(PspResponse.Approved.class);
    }

    @Test
    void the_bulkhead_slot_is_released_when_the_call_throws() {
        psp.answer = () -> {
            throw new IllegalStateException("boom");
        };
        assertThatThrownBy(() -> adapter.authorize(request())).isInstanceOf(IllegalStateException.class);
        psp.answer = () -> new PspResponse.Approved(new PspReference("auth_5"));

        assertThat(adapter.authorize(request())).isInstanceOf(PspResponse.Approved.class);
    }

    @Test
    void a_full_bulkhead_gives_the_half_open_trial_slot_back() throws Exception {
        // 2 trial calls, 1 call in flight.
        PspResilienceProperties settings = new PspResilienceProperties(true, 4, 4, 50, WAIT, 2, 1, Duration.ZERO);
        ResilientPspAdapter guarded = new ResilientPspAdapter(psp, List.of("SANDBOX"), settings, clock,
                new PrometheusMeterRegistry(PrometheusConfig.DEFAULT));
        psp.answer = () -> PspResponse.Unavailable.pspFault("psp_http_503");
        for (int i = 0; i < 4; i++) {
            guarded.authorize(request());
        }
        clock.advance(WAIT);
        // Trial 1: a lookup that holds the only bulkhead slot.
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        psp.lookup = () -> {
            inFlight.countDown();
            await(finish);
            return new PspLookup.NotFound();
        };
        CompletableFuture<PspLookup> slow = CompletableFuture.supplyAsync(() -> guarded.lookup(SANDBOX, "k"));
        assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();

        // Trial 2 granted, then bulkhead full: the slot must come back, or the next caller would see circuit_open.
        PspResponse.Unavailable bulkheadFull = new PspResponse.Unavailable(ResilientPspAdapter.BULKHEAD_FULL);
        assertThat(guarded.authorize(request())).isEqualTo(bulkheadFull);
        assertThat(guarded.authorize(request())).isEqualTo(bulkheadFull);

        finish.countDown();
        slow.get(5, TimeUnit.SECONDS);
        psp.answer = () -> new PspResponse.Approved(new PspReference("auth_6"));
        assertThat(guarded.authorize(request())).isInstanceOf(PspResponse.Approved.class);
        assertThat(guarded.state("SANDBOX")).as("2 successful trials").contains(State.CLOSED);
    }

    // ------------------------------------------------------------------ helpers

    private void openSandbox() {
        psp.answer = () -> PspResponse.Unavailable.pspFault("psp_http_503");
        for (int i = 0; i < 4; i++) {
            adapter.authorize(request());
        }
        assertThat(resilient.state("SANDBOX")).contains(State.OPEN);
    }

    private long count(String operation, String outcome) {
        var timer = registry.find(MeteredPspAdapter.REQUESTS)
                .tags("psp", "SANDBOX", "operation", operation, "outcome", outcome).timer();
        return timer == null ? 0 : timer.count();
    }

    @SuppressWarnings("unchecked")
    private static <T, E extends Throwable> T sneakyThrow(Throwable e) throws E {
        throw (E) e;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Money eur(long minor) {
        return Money.of(minor, "EUR");
    }

    private static AuthorizationRequest request() {
        return new AuthorizationRequest(SANDBOX, new PaymentId(UUID.randomUUID()), SANDBOX.merchantId(),
                new IdempotencyKey("order-0001"), eur(10_00), new PspToken("tok_visa_4242"),
                new EncryptedPayload(new byte[64], "k1"));
    }

    private static final class ScriptedPort implements PspAdapterPort {
        final AtomicInteger calls = new AtomicInteger();
        volatile Supplier<PspResponse> answer = () -> new PspResponse.Approved(new PspReference("auth_0"));
        volatile Supplier<PspLookup> lookup = PspLookup.NotFound::new;

        @Override
        public PspResponse authorize(AuthorizationRequest request) {
            calls.incrementAndGet();
            return answer.get();
        }

        @Override
        public PspResponse capture(PspContract contract, PspReference authorization, Money amount, String key) {
            calls.incrementAndGet();
            return answer.get();
        }

        @Override
        public PspResponse voidAuthorization(PspContract contract, PspReference authorization, String key) {
            calls.incrementAndGet();
            return answer.get();
        }

        @Override
        public PspResponse refund(PspContract contract, PspReference authorization, Money amount, String key) {
            calls.incrementAndGet();
            return answer.get();
        }

        @Override
        public PspLookup lookup(PspContract contract, String key) {
            calls.incrementAndGet();
            return lookup.get();
        }
    }
}
