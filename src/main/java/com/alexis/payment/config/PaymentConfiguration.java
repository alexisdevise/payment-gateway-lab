package com.alexis.payment.config;

import com.alexis.payment.adapter.in.web.security.ApiKeyAuthenticationProvider;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.adapter.out.psp.MeteredPspAdapter;
import com.alexis.payment.adapter.out.psp.PspConnector;
import com.alexis.payment.adapter.out.psp.RoutingPspAdapter;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBHttpClient;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBProperties;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBPspConnector;
import com.alexis.payment.adapter.out.psp.resilience.PspResilienceProperties;
import com.alexis.payment.adapter.out.psp.resilience.ResilientPspAdapter;
import com.alexis.payment.adapter.in.scheduling.ReconciliationProperties;
import com.alexis.payment.adapter.out.psp.sandbox.HttpSandboxPspApi;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspApi;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspConnector;
import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspProperties;
import com.alexis.payment.adapter.out.psp.sandbox.SimulatedSandboxPspApi;
import com.alexis.payment.application.PaymentService;
import com.alexis.payment.application.PspEventService;
import com.alexis.payment.application.ReconciliationService;
import com.alexis.payment.domain.port.out.PaymentRepositoryPort;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import com.alexis.payment.domain.port.out.PspContractPort;
import com.alexis.payment.domain.port.out.PspEventLogPort;
import com.alexis.payment.domain.port.out.UnscopedPaymentLookupPort;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.Arrays;
import java.util.List;

/**
 * Composition root: the only place that knows which adapter implements which port.
 * Domain and application classes carry no Spring annotation.
 */
@Configuration
class PaymentConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    PaymentService paymentService(PaymentRepositoryPort payments, PspContractPort contracts, PspAdapterPort psp,
                                  Clock clock) {
        return new PaymentService(payments, contracts, psp, clock);
    }

    /** Always defined; the scheduler that triggers it is optional (ReconciliationSchedulingConfiguration). */
    @Bean
    ReconciliationService reconciliationService(PaymentRepositoryPort payments, PspContractPort contracts,
                                                PspAdapterPort psp, Clock clock) {
        return new ReconciliationService(payments, contracts, psp, clock);
    }

    /** Signed PSP webhooks (docs/adr/0008): no PSP call, just the same transitions as PspCalls. */
    @Bean
    PspEventService pspEventService(PaymentRepositoryPort payments, UnscopedPaymentLookupPort lookup,
                                    PspEventLogPort events, PspContractPort contracts, Clock clock) {
        return new PspEventService(payments, lookup, events, contracts, clock);
    }

    @Bean
    AesGcmPayloadCipher payloadCipher(CryptoProperties properties) {
        return new AesGcmPayloadCipher(properties.keys());
    }

    /** Default ({@code payment.psp.sandbox.mode=simulated} or unset): the PSP runs in-process, no network. */
    @Bean
    @ConditionalOnProperty(name = "payment.psp.sandbox.mode", havingValue = "simulated", matchIfMissing = true)
    SimulatedSandboxPspApi simulatedSandboxPspApi() {
        return new SimulatedSandboxPspApi();
    }

    /**
     * {@code payment.psp.sandbox.mode=http}: the sandbox PSP over HTTP. Fails the startup if the call timeout is not
     * well below the reconciliation min-age (ADR-0004) or if the API key file cannot be read. Closed on shutdown
     * (inferred close()).
     */
    @Bean
    @ConditionalOnProperty(name = "payment.psp.sandbox.mode", havingValue = "http")
    HttpSandboxPspApi httpSandboxPspApi(SandboxPspProperties sandbox, ReconciliationProperties reconciliation) {
        sandbox.requireCallTimeoutWellBelow(reconciliation.minAge());
        return new HttpSandboxPspApi(sandbox.baseUrl(), sandbox.connectTimeout(), sandbox.readTimeout(),
                sandbox.readApiKey());
    }

    /**
     * {@code sandbox} is injected so the properties are always bound and validated: a mistyped mode (neither bean
     * above) fails the startup with the binding error rather than with a missing SandboxPspApi bean.
     */
    @Bean
    SandboxPspConnector sandboxPspConnector(AesGcmPayloadCipher cipher, JsonMapper jsonMapper,
                                            SandboxPspProperties sandbox, SandboxPspApi sandboxPspApi) {
        return new SandboxPspConnector(cipher, jsonMapper, sandboxPspApi);
    }

    /**
     * {@code payment.psp.acquirer-b.enabled=true} (default false): the second acquirer over HTTP. Same startup checks as
     * the sandbox in http mode (call timeout vs reconciliation min-age, signing secret file). Closed on shutdown
     * (inferred close()).
     */
    @Bean
    @ConditionalOnProperty(name = "payment.psp.acquirer-b.enabled", havingValue = "true")
    AcquirerBHttpClient acquirerBHttpClient(AcquirerBProperties acquirerB, ReconciliationProperties reconciliation,
                                            Clock clock) {
        acquirerB.requireCallTimeoutWellBelow(reconciliation.minAge());
        byte[] secret = acquirerB.readSigningSecret();
        try {
            return new AcquirerBHttpClient(acquirerB.baseUrl(), acquirerB.connectTimeout(), acquirerB.readTimeout(),
                    secret, clock);
        } finally {
            Arrays.fill(secret, (byte) 0); // copied into the SecretKeySpec: best effort, no second copy in heap
        }
    }

    /** Registered as one more {@link PspConnector}: routing, circuit breaker, bulkhead and metrics pick it up. */
    @Bean
    @ConditionalOnProperty(name = "payment.psp.acquirer-b.enabled", havingValue = "true")
    AcquirerBPspConnector acquirerBPspConnector(AesGcmPayloadCipher cipher, JsonMapper jsonMapper,
                                                AcquirerBHttpClient acquirerBHttpClient) {
        return new AcquirerBPspConnector(cipher, jsonMapper, acquirerBHttpClient);
    }

    /**
     * Primary: connectors also implement PspAdapterPort, but the application must only see the router, wrapped in
     * Metered(Resilient(Routing)): the circuit breaker / bulkhead per PSP sits before the call, and the metrics
     * decorator outside it sees the short-circuited calls under their own outcome (circuit_open, bulkhead_full).
     */
    @Bean
    @Primary
    PspAdapterPort pspAdapter(List<PspConnector> connectors, MeterRegistry meterRegistry,
                              PspResilienceProperties resilience, Clock clock) {
        PspAdapterPort routing = new RoutingPspAdapter(connectors);
        PspAdapterPort guarded = resilience.enabled()
                ? new ResilientPspAdapter(routing, connectors.stream().map(PspConnector::pspCode).toList(),
                        resilience, clock, meterRegistry)
                : routing;
        return new MeteredPspAdapter(guarded, meterRegistry);
    }

    /**
     * The {@code X-Api-Key} check of the security filter chains (ApiSecurityConfiguration). Declared here, in every
     * mode (also without a web server), so that a missing consumer list fails the startup. Being an
     * AuthenticationProvider bean, it also makes Boot's UserDetailsServiceAutoConfiguration back off: no default user,
     * no generated password.
     */
    @Bean
    ApiKeyAuthenticationProvider apiKeyAuthenticationProvider(ConsumerProperties consumers) {
        return new ApiKeyAuthenticationProvider(consumers);
    }
}
