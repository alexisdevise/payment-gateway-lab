package com.alexis.payment.adapter.in.web;

import com.alexis.payment.domain.exception.PspUnavailableException;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ProblemDetailsHandlerTest {

    private final ProblemDetailsHandler handler = new ProblemDetailsHandler();

    @Test
    void unavailable_is_503_with_the_default_retry_after() {
        var response = handler.handleDomain(new PspUnavailableException(id(), OperationType.AUTHORIZATION));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(response.getBody().getProperties()).containsEntry("code", "psp_unavailable");
    }

    @Test
    void an_open_circuit_sets_retry_after_to_its_remaining_wait_rounded_up_to_10_s() {
        var response = handler.handleDomain(new PspUnavailableException(id(), OperationType.CAPTURE,
                Duration.ofMillis(12_300)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("20");
    }

    @Test
    void retry_after_is_a_coarse_bucket_never_below_the_default() {
        assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ZERO)).isEqualTo(2);
        assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1))).isEqualTo(10);
        assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofSeconds(10))).isEqualTo(10);
        assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(10_001))).isEqualTo(20);
        assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofSeconds(30))).isEqualTo(30);
        assertThat(ProblemDetailsHandler.retryAfterSeconds(null)).isEqualTo(2);
    }

    private static PaymentId id() {
        return new PaymentId(UUID.randomUUID());
    }
}
