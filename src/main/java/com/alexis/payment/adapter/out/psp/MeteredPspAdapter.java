package com.alexis.payment.adapter.out.psp;

import com.alexis.payment.adapter.out.psp.resilience.ResilientPspAdapter;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Decorator of the {@link PspAdapterPort} seen by the application: times every PSP call and counts the money moved.
 * The application and the domain stay free of Micrometer.
 *
 * <p>Meters (Prometheus names in parentheses):
 * <ul>
 *   <li>{@value #REQUESTS} ({@code payment_psp_requests_seconds_*}), timer with histogram, tags {@code psp},
 *       {@code operation} (authorize, capture, void, refund, lookup) and {@code outcome} (approved, declined,
 *       invalid_payload, unavailable, circuit_open, bulkhead_full, error; for lookup: found, not_found, unavailable,
 *       circuit_open, bulkhead_full, unsupported, error). {@code circuit_open} / {@code bulkhead_full}: rejected by
 *       {@link ResilientPspAdapter} without calling the PSP (time near zero: leave them out of latency queries);</li>
 *   <li>{@value #APPROVED_AMOUNT} ({@code payment_psp_approved_amount_minor_total}), counter of the amount in
 *       minor units approved by the PSP, tags {@code psp}, {@code operation} (authorize, capture, refund) and
 *       {@code currency}.</li>
 * </ul>
 * Wraps the {@link ResilientPspAdapter} (Metered(Resilient(Routing))): short-circuited calls are seen, under their
 * own outcome, and the time of a call that went through includes at most {@code bulkhead-max-wait} of queueing.
 * Tags are bounded sets only: never a payment id, a merchant, a PSP reference or a reason code coming from the PSP.
 */
public class MeteredPspAdapter implements PspAdapterPort {

    public static final String REQUESTS = "payment.psp.requests";
    public static final String APPROVED_AMOUNT = "payment.psp.approved.amount.minor";

    private final PspAdapterPort delegate;
    private final MeterRegistry registry;

    public MeteredPspAdapter(PspAdapterPort delegate, MeterRegistry registry) {
        this.delegate = delegate;
        this.registry = registry;
    }

    @Override
    public PspResponse authorize(AuthorizationRequest request) {
        return call(request.contract(), "authorize", request.amount(), () -> delegate.authorize(request));
    }

    @Override
    public PspResponse capture(PspContract contract, PspReference authorization, Money amount, String key) {
        return call(contract, "capture", amount, () -> delegate.capture(contract, authorization, amount, key));
    }

    @Override
    public PspResponse voidAuthorization(PspContract contract, PspReference authorization, String key) {
        // No amount moves on a void: nothing counted in APPROVED_AMOUNT.
        return call(contract, "void", null, () -> delegate.voidAuthorization(contract, authorization, key));
    }

    @Override
    public PspResponse refund(PspContract contract, PspReference authorization, Money amount, String key) {
        return call(contract, "refund", amount, () -> delegate.refund(contract, authorization, amount, key));
    }

    @Override
    public PspLookup lookup(PspContract contract, String key) {
        return timed(contract, "lookup", () -> delegate.lookup(contract, key), MeteredPspAdapter::outcomeOf);
    }

    private PspResponse call(PspContract contract, String operation, Money amount, Supplier<PspResponse> psp) {
        PspResponse response = timed(contract, operation, psp, MeteredPspAdapter::outcomeOf);
        if (amount != null && response instanceof PspResponse.Approved) {
            // A replay with the same PSP key gets the same approval again: counted again too. The counter measures
            // approvals seen, the journal (payment_operation) stays the accounting record.
            Counter.builder(APPROVED_AMOUNT)
                    .description("Amount approved by the PSP, in minor units of the currency")
                    .tag("psp", contract.pspCode())
                    .tag("operation", operation)
                    .tag("currency", amount.currency().getCurrencyCode())
                    .register(registry)
                    .increment(amount.amountMinor());
        }
        return response;
    }

    private <T> T timed(PspContract contract, String operation, Supplier<T> psp, Function<T, String> outcome) {
        Timer.Sample sample = Timer.start(registry);
        String result = "error";
        try {
            T response = psp.get();
            result = outcome.apply(response);
            return response;
        } finally {
            sample.stop(Timer.builder(REQUESTS)
                    .description("PSP calls, by operation and outcome")
                    .tag("psp", contract.pspCode())
                    .tag("operation", operation)
                    .tag("outcome", result)
                    .publishPercentileHistogram()
                    .register(registry));
        }
    }

    private static String outcomeOf(PspResponse response) {
        return switch (response) {
            case PspResponse.Approved ignored -> "approved";
            // Rejected by our own connector before the PSP (decryption / mapping): a key or consumer problem.
            case PspResponse.Declined declined when PspConnector.INVALID_CONSUMER_PAYLOAD.equals(declined.reasonCode())
                    -> "invalid_payload";
            case PspResponse.Declined ignored -> "declined";
            case PspResponse.Unavailable unavailable -> unavailableOutcome(unavailable.reason());
        };
    }

    private static String outcomeOf(PspLookup lookup) {
        return switch (lookup) {
            case PspLookup.Found ignored -> "found";
            case PspLookup.NotFound ignored -> "not_found";
            case PspLookup.Unavailable unavailable -> unavailableOutcome(unavailable.reason());
            case PspLookup.Unsupported ignored -> "unsupported";
        };
    }

    /** Short-circuited by {@link ResilientPspAdapter} (PSP not called) or a real unknown outcome. */
    private static String unavailableOutcome(String reason) {
        if (ResilientPspAdapter.CIRCUIT_OPEN.equals(reason)) {
            return "circuit_open";
        }
        if (ResilientPspAdapter.BULKHEAD_FULL.equals(reason)) {
            return "bulkhead_full";
        }
        return "unavailable";
    }
}
