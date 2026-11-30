package com.alexis.payment.adapter.in.web.webhook;

import com.alexis.payment.adapter.in.web.webhook.PspWebhookAuthenticationFilter.VerifiedWebhook;
import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Outcome;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.PspEvent;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Result;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/**
 * {@code POST /api/v1/psp/{pspCode}/webhooks} (docs/adr/0008). Reached only through the webhook security chain, once
 * {@link PspWebhookAuthenticationFilter} has verified the signature of the raw body; parses exactly those bytes.
 *
 * <p>Answers, all RFC 7807 except the 200:
 * <ul>
 *   <li>200 {@code {"status":"received"}} for every processed event, applied, ignored, conflicting or duplicate: the
 *       same body whatever we did with it, so the answer tells a PSP nothing it did not know (and a PSP never retries a
 *       2xx);</li>
 *   <li>400 {@code invalid_request}: signed but unreadable (the PSP must fix its payload: retrying will not help);</li>
 *   <li>503 {@code concurrent_update} + {@code Retry-After}: the payment kept changing under the event (client retry,
 *       reconciliation), nothing recorded: the PSP redelivers;</li>
 *   <li>401 / 404 / 413 / 415: from the filter.</li>
 * </ul>
 * Logs event id, payment id and outcome; never the body, the signature, the account or a PSP text. A CONFLICT is an
 * ERROR log and {@code payment.psp.webhook.events{outcome="conflict"}}: an alert, never a silent overwrite.
 */
@RestController
class PspWebhookController {

    static final long RETRY_AFTER_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(PspWebhookController.class);

    private final HandlePspEventUseCase events;
    private final PspWebhooks webhooks;
    private final PspWebhookMetrics metrics;

    PspWebhookController(HandlePspEventUseCase events, PspWebhooks webhooks, PspWebhookMetrics metrics) {
        this.events = events;
        this.webhooks = webhooks;
        this.metrics = metrics;
    }

    @PostMapping(PspWebhookAuthenticationFilter.PATH)
    ResponseEntity<?> receive(@PathVariable String pspCode, HttpServletRequest request) {
        // Set by the filter for this very PSP code only; the chain refuses the request without it.
        if (!(request.getAttribute(PspWebhookAuthenticationFilter.VERIFIED_BODY) instanceof VerifiedWebhook verified)
                || !verified.pspCode().equals(pspCode)) {
            throw new IllegalStateException("Webhook reached the controller without a verified body");
        }
        PspWebhookVerifier verifier = webhooks.find(pspCode).orElseThrow();
        PspEvent event;
        try {
            event = verifier.parse(verified.body());
        } catch (MalformedWebhookException e) {
            metrics.event(pspCode, "malformed");
            log.warn("PSP webhook {}: signed body rejected ({})", pspCode, e.getMessage());
            return ResponseEntity.badRequest()
                    .body(problem(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage()));
        }
        Result result;
        try {
            result = events.handle(event);
        } catch (ConcurrentPaymentUpdateException e) {
            metrics.event(pspCode, "retry_later");
            log.warn("PSP webhook {} event {}: payment changed concurrently twice, redelivery requested", pspCode,
                    event.eventId());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(RETRY_AFTER_SECONDS))
                    .body(problem(HttpStatus.SERVICE_UNAVAILABLE, "concurrent_update",
                            "The payment is being updated, retry later"));
        }
        metrics.event(pspCode, result.outcome().name().toLowerCase(Locale.ROOT));
        if (result.outcome() == Outcome.CONFLICT) {
            log.error("PSP webhook {} event {} CONFLICTS with payment {} ({} {} {}): left unchanged, check it in the "
                            + "PSP back office", pspCode, event.eventId(), result.paymentId(), event.operation(),
                    event.approved() ? "approved" : "declined", result.reason());
        } else {
            log.info("PSP webhook {} event {} ({} {}): {}{} payment {}", pspCode, event.eventId(), event.operation(),
                    event.approved() ? "approved" : "declined", result.outcome(),
                    result.reason() == null ? "" : " (" + result.reason() + ")", result.paymentId());
        }
        return ResponseEntity.ok(Map.of("status", "received"));
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:payment-gateway:problem:" + code));
        problem.setProperty("code", code);
        return problem;
    }
}
