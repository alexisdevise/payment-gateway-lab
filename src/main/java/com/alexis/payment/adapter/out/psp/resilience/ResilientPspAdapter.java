package com.alexis.payment.adapter.out.psp.resilience;

import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.Permit;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.State;
import com.alexis.payment.adapter.out.psp.resilience.CircuitBreaker.Transition;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Decorator of the {@link PspAdapterPort}: one {@link CircuitBreaker} and one {@link Bulkhead} per PSP code (the
 * {@code psp_code} of the contract), so a PSP that is down or slow does not hold the threads of the payments routed
 * to the others.
 *
 * <p>Why short-circuiting is safe (ADR-0003, ADR-0004): when the circuit is open or the bulkhead full, the PSP is NOT
 * called and the answer is {@link PspResponse.Unavailable} ({@value #CIRCUIT_OPEN} / {@value #BULKHEAD_FULL}).
 * Nothing was sent, so nothing can have been charged; the intent recorded before the call (INITIATED payment, claimed
 * follow-up) stays, the client gets a 503 and retries with the same Idempotency-Key, or the reconciliation job
 * replays it, both with the same PSP idempotency key as the call that was never made. At most one execution at the
 * PSP, whichever attempt gets through first.
 *
 * <p>What the breaker counts. The breaker is shared by every merchant of the PSP, so only answers that say the PSP
 * itself is down may count against it, never answers one caller can provoke with its own requests:
 * <ul>
 *   <li>failure: {@code Unavailable} flagged {@link PspResponse.Unavailable#pspFault() pspFault} (5xx, 429, timeout,
 *       transport error, set by the transport) and exceptions (rethrown);</li>
 *   <li>success: Approved, Declined, and the lookup answers Found, NotFound, Unsupported;</li>
 *   <li>neither (permit released, no trial consumed): {@code Unavailable} without pspFault (request rejected with a
 *       3xx / 4xx, unreadable or pending answer), and {@code Declined(invalid_consumer_payload)}, rejected by our own
 *       connector before the PSP was called.</li>
 * </ul>
 *
 * <p>Lookups go through the same breaker and bulkhead: they reach the same PSP, and a lookup storm of the
 * reconciliation job must not keep a sick PSP busy. An open circuit answers {@link PspLookup.Unavailable}, never
 * {@link PspLookup.NotFound} (which would give the operation up for good): the job defers the payment and asks again.
 *
 * <p>Codes with no breaker (no connector deployed for them) go straight to the delegate, which rejects them: the set
 * of breakers, and so of {@code psp} tags, is bounded by the connectors.
 *
 * <p>Meters: {@value #CIRCUIT_STATE} (gauge, 0 closed, 1 half-open, 2 open, tag {@code psp}) and
 * {@value #CIRCUIT_TRANSITIONS} (counter, tags {@code psp}, {@code from}, {@code to}, the four possible transitions
 * registered at startup so that the first one is visible to {@code increase()}). Short-circuited calls are counted
 * by the outer {@code MeteredPspAdapter} under the outcomes {@code circuit_open} / {@code bulkhead_full}.
 */
public class ResilientPspAdapter implements PspAdapterPort {

    public static final String CIRCUIT_OPEN = "psp_circuit_open";
    public static final String BULKHEAD_FULL = "psp_bulkhead_full";
    public static final String CIRCUIT_STATE = "payment.psp.circuit.state";
    public static final String CIRCUIT_TRANSITIONS = "payment.psp.circuit.transitions";

    /** Every transition {@link CircuitBreaker} can make. */
    static final List<Transition> TRANSITIONS = List.of(new Transition(State.CLOSED, State.OPEN),
            new Transition(State.OPEN, State.HALF_OPEN), new Transition(State.HALF_OPEN, State.OPEN),
            new Transition(State.HALF_OPEN, State.CLOSED));

    private static final Logger log = LoggerFactory.getLogger(ResilientPspAdapter.class);

    private enum Verdict { SUCCESS, FAILURE, NEUTRAL }

    private record Guard(CircuitBreaker breaker, Bulkhead bulkhead) {
    }

    private final PspAdapterPort delegate;
    private final Map<String, Guard> guards;

    public ResilientPspAdapter(PspAdapterPort delegate, Collection<String> pspCodes, PspResilienceProperties settings,
                               Clock clock, MeterRegistry registry) {
        this.delegate = delegate;
        this.guards = pspCodes.stream().distinct().collect(Collectors.toUnmodifiableMap(Function.identity(),
                psp -> guard(psp, settings, clock, registry)));
    }

    private static Guard guard(String psp, PspResilienceProperties settings, Clock clock, MeterRegistry registry) {
        Map<Transition, Counter> counters = TRANSITIONS.stream().collect(Collectors.toUnmodifiableMap(
                Function.identity(), transition -> Counter.builder(CIRCUIT_TRANSITIONS)
                        .description("Circuit breaker state changes of the PSP")
                        .tag("psp", psp)
                        .tag("from", name(transition.from()))
                        .tag("to", name(transition.to()))
                        .register(registry)));
        CircuitBreaker breaker = new CircuitBreaker(settings.slidingWindowSize(), settings.minimumCalls(),
                settings.failureRateThreshold(), settings.waitInOpen(), settings.halfOpenCalls(), clock,
                transition -> onTransition(psp, transition, counters));
        Gauge.builder(CIRCUIT_STATE, breaker, b -> stateValue(b.state()))
                .description("Circuit breaker state of the PSP: 0 closed, 1 half-open, 2 open")
                .tag("psp", psp)
                .register(registry);
        return new Guard(breaker, new Bulkhead(settings.bulkheadMaxConcurrentCalls(), settings.bulkheadMaxWait()));
    }

    /** Called under the breaker lock: one counter increment and one log line, no payment data. */
    private static void onTransition(String psp, Transition transition, Map<Transition, Counter> counters) {
        counters.get(transition).increment();
        if (transition.to() == State.OPEN) {
            log.warn("PSP {} circuit {} -> {}: calls short-circuited as unavailable", psp, name(transition.from()),
                    name(transition.to()));
        } else {
            log.info("PSP {} circuit {} -> {}", psp, name(transition.from()), name(transition.to()));
        }
    }

    static int stateValue(State state) {
        return switch (state) {
            case CLOSED -> 0;
            case HALF_OPEN -> 1;
            case OPEN -> 2;
        };
    }

    private static String name(State state) {
        return state.name().toLowerCase(Locale.ROOT);
    }

    /** State of the breaker of {@code psp}; empty for a code without connector. For tests and diagnostics. */
    public Optional<State> state(String psp) {
        return Optional.ofNullable(guards.get(psp)).map(g -> g.breaker().state());
    }

    @Override
    public PspResponse authorize(AuthorizationRequest request) {
        return call(request.contract(), () -> delegate.authorize(request));
    }

    @Override
    public PspResponse capture(PspContract contract, PspReference authorization, Money amount, String key) {
        return call(contract, () -> delegate.capture(contract, authorization, amount, key));
    }

    @Override
    public PspResponse voidAuthorization(PspContract contract, PspReference authorization, String key) {
        return call(contract, () -> delegate.voidAuthorization(contract, authorization, key));
    }

    @Override
    public PspResponse refund(PspContract contract, PspReference authorization, Money amount, String key) {
        return call(contract, () -> delegate.refund(contract, authorization, amount, key));
    }

    @Override
    public PspLookup lookup(PspContract contract, String key) {
        return guarded(contract, () -> delegate.lookup(contract, key), ResilientPspAdapter::verdict,
                (reason, retryAfter) -> new PspLookup.Unavailable(reason));
    }

    private PspResponse call(PspContract contract, Supplier<PspResponse> psp) {
        return guarded(contract, psp, ResilientPspAdapter::verdict,
                (reason, retryAfter) -> new PspResponse.Unavailable(reason, retryAfter, false));
    }

    private static Verdict verdict(PspResponse response) {
        return switch (response) {
            case PspResponse.Approved ignored -> Verdict.SUCCESS;
            // Rejected by our connector before the PSP was called: says nothing about the PSP.
            case PspResponse.Declined declined when PspConnector.INVALID_CONSUMER_PAYLOAD.equals(declined.reasonCode())
                    -> Verdict.NEUTRAL;
            case PspResponse.Declined ignored -> Verdict.SUCCESS;
            case PspResponse.Unavailable unavailable -> unavailable.pspFault() ? Verdict.FAILURE : Verdict.NEUTRAL;
        };
    }

    private static Verdict verdict(PspLookup lookup) {
        return switch (lookup) {
            case PspLookup.Unavailable unavailable -> unavailable.pspFault() ? Verdict.FAILURE : Verdict.NEUTRAL;
            case PspLookup.Found ignored -> Verdict.SUCCESS;
            case PspLookup.NotFound ignored -> Verdict.SUCCESS;
            case PspLookup.Unsupported ignored -> Verdict.SUCCESS;
        };
    }

    @FunctionalInterface
    private interface Rejection<T> {
        T answer(String reason, Duration retryAfter);
    }

    private <T> T guarded(PspContract contract, Supplier<T> psp, Function<T, Verdict> verdict, Rejection<T> rejected) {
        Guard guard = guards.get(contract.pspCode());
        if (guard == null) {
            return psp.get();
        }
        Optional<Permit> granted = guard.breaker().tryAcquire();
        if (granted.isEmpty()) {
            // Upper bound of the wait left, for the Retry-After header; at least 1 s past the wait (next call trials).
            Duration left = guard.breaker().remainingOpen();
            return rejected.answer(CIRCUIT_OPEN, left.isZero() ? Duration.ofSeconds(1) : left);
        }
        Permit permit = granted.get();
        if (!guard.bulkhead().tryAcquire()) {
            permit.release(); // not called: neither a failure nor a half-open trial
            return rejected.answer(BULKHEAD_FULL, null);
        }
        boolean recorded = false;
        try {
            T answer = psp.get();
            switch (verdict.apply(answer)) {
                case SUCCESS -> permit.onSuccess();
                case FAILURE -> permit.onFailure();
                case NEUTRAL -> permit.release();
            }
            recorded = true;
            return answer;
        } finally {
            if (!recorded) {
                // Anything thrown, a sneaky-thrown checked exception included: a failure, never a leaked permit.
                permit.onFailure();
            }
            guard.bulkhead().release();
        }
    }
}
