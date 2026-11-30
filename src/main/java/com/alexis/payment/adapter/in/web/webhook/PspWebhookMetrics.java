package com.alexis.payment.adapter.in.web.webhook;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Webhook meters, registered at startup for every enabled PSP (a 0 exists before the first event, so rate() and
 * absence alerts work), tags from closed sets only: never an event id, a payment id or an account.
 * <ul>
 *   <li>{@value #EVENTS} ({@code payment_psp_webhook_events_total}), tags {@code psp}, {@code outcome}: applied,
 *       ignored, duplicate, conflict (alert), malformed (signed but unreadable, 400), retry_later (503, lost optimistic
 *       lock twice);</li>
 *   <li>{@value #REJECTIONS} ({@code payment_psp_webhook_rejections_total}), tags {@code psp}, {@code reason}:
 *       missing_signature, invalid_signature, stale_timestamp (401), too_large (413), unsupported_media_type (415).
 *       Requests to an unknown PSP code are not counted (404, any PSP code would become a tag value).</li>
 * </ul>
 */
public class PspWebhookMetrics {

    public static final String EVENTS = "payment.psp.webhook.events";
    public static final String REJECTIONS = "payment.psp.webhook.rejections";

    public static final List<String> OUTCOMES =
            List.of("applied", "ignored", "duplicate", "conflict", "malformed", "retry_later");
    public static final List<String> REJECTION_REASONS = List.of("missing_signature", "invalid_signature",
            "stale_timestamp", "too_large", "unsupported_media_type");

    private final Map<String, Counter> counters = new HashMap<>();

    public PspWebhookMetrics(MeterRegistry registry, PspWebhooks webhooks) {
        for (String psp : webhooks.pspCodes()) {
            for (String outcome : OUTCOMES) {
                counters.put(key(EVENTS, psp, outcome), Counter.builder(EVENTS)
                        .description("PSP webhook events received with a valid signature, by outcome")
                        .tag("psp", psp).tag("outcome", outcome).register(registry));
            }
            for (String reason : REJECTION_REASONS) {
                counters.put(key(REJECTIONS, psp, reason), Counter.builder(REJECTIONS)
                        .description("PSP webhook deliveries rejected before processing, by reason")
                        .tag("psp", psp).tag("reason", reason).register(registry));
            }
        }
    }

    public void event(String psp, String outcome) {
        increment(EVENTS, psp, outcome);
    }

    public void rejection(String psp, String reason) {
        increment(REJECTIONS, psp, reason);
    }

    private void increment(String meter, String psp, String value) {
        Counter counter = counters.get(key(meter, psp, value));
        if (counter == null) {
            throw new IllegalArgumentException("Unregistered " + meter + " tag value: " + value);
        }
        counter.increment();
    }

    private static String key(String meter, String psp, String value) {
        return meter + '|' + psp + '|' + value;
    }
}
