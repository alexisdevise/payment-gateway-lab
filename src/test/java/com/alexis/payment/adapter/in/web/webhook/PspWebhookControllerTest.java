package com.alexis.payment.adapter.in.web.webhook;

import com.alexis.payment.adapter.in.web.webhook.PspWebhookAuthenticationFilter.VerifiedWebhook;
import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Outcome;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.PspEvent;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Result;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the controller answers for each use-case result, without HTTP (the chain is covered by the ITs). */
class PspWebhookControllerTest {

    private static final String PSP = "acquirer_b";
    private static final PspEvent EVENT = new PspEvent(PSP, "evt_1", OperationType.AUTHORIZATION, "acct",
            PaymentId.newId() + ":authorize", Money.of(100, "EUR"), new PspResponse.Approved(new PspReference("p")),
            Instant.parse("2026-11-30T10:00:00Z"));

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private boolean malformed;
    private final PspWebhookVerifier verifier = new PspWebhookVerifier() {
        @Override
        public String pspCode() {
            return PSP;
        }

        @Override
        public String signatureHeader() {
            return "X-Sig";
        }

        @Override
        public int maxBodyBytes() {
            return 1024;
        }

        @Override
        public SignatureCheck precheck(String signature) {
            return SignatureCheck.VALID;
        }

        @Override
        public SignatureCheck verify(String signature, byte[] body) {
            return SignatureCheck.VALID;
        }

        @Override
        public PspEvent parse(byte[] body) {
            if (malformed) {
                throw new MalformedWebhookException("amount must be an object");
            }
            return EVENT;
        }
    };
    private final PspWebhooks webhooks = new PspWebhooks(List.of(verifier));
    private final PspWebhookMetrics metrics = new PspWebhookMetrics(registry, webhooks);

    @Test
    void a_twice_lost_optimistic_lock_asks_the_psp_to_redeliver_with_503_and_retry_after() {
        ResponseEntity<?> response = controller(event -> {
            throw new ConcurrentPaymentUpdateException(PaymentId.newId());
        }).receive(PSP, verifiedRequest(PSP));

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .isEqualTo(Long.toString(PspWebhookController.RETRY_AFTER_SECONDS));
        assertThat(((ProblemDetail) response.getBody()).getProperties()).containsEntry("code", "concurrent_update");
        assertThat(count("retry_later")).isEqualTo(1);
    }

    @Test
    void every_processed_outcome_gets_the_same_200_and_its_own_metric() {
        for (Outcome outcome : Outcome.values()) {
            ResponseEntity<?> response = controller(event -> new Result(outcome, null, null))
                    .receive(PSP, verifiedRequest(PSP));
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo(Map.of("status", "received"));
            assertThat(count(outcome.name().toLowerCase())).as(outcome.name()).isEqualTo(1);
        }
    }

    @Test
    void a_signed_but_unreadable_body_is_a_400_problem() {
        malformed = true;
        ResponseEntity<?> response = controller(event -> {
            throw new AssertionError("never called");
        }).receive(PSP, verifiedRequest(PSP));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(((ProblemDetail) response.getBody()).getProperties()).containsEntry("code", "invalid_request");
        assertThat(count("malformed")).isEqualTo(1);
    }

    @Test
    void a_body_not_verified_for_this_psp_never_reaches_the_use_case() {
        PspWebhookController controller = controller(event -> {
            throw new AssertionError("never called");
        });
        assertThatThrownBy(() -> controller.receive(PSP, new MockHttpServletRequest()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> controller.receive(PSP, verifiedRequest("SANDBOX")))
                .isInstanceOf(IllegalStateException.class);
    }

    private PspWebhookController controller(HandlePspEventUseCase useCase) {
        return new PspWebhookController(useCase, webhooks, metrics);
    }

    private static MockHttpServletRequest verifiedRequest(String verifiedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/psp/" + PSP + "/webhooks");
        request.setAttribute(PspWebhookAuthenticationFilter.VERIFIED_BODY, new VerifiedWebhook(verifiedFor, new byte[0]));
        return request;
    }

    private double count(String outcome) {
        return registry.get(PspWebhookMetrics.EVENTS).tags("psp", PSP, "outcome", outcome).counter().count();
    }
}
