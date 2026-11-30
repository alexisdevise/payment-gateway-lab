package com.alexis.payment.config;

import com.alexis.payment.adapter.in.web.webhook.PspWebhookMetrics;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookVerifier;
import com.alexis.payment.adapter.in.web.webhook.PspWebhooks;
import com.alexis.payment.adapter.in.web.webhook.acquirerb.AcquirerBWebhookProperties;
import com.alexis.payment.adapter.in.web.webhook.acquirerb.AcquirerBWebhookVerifier;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;

/**
 * Inbound PSP webhooks (docs/adr/0008): one {@link PspWebhookVerifier} per PSP whose webhooks are enabled, gathered in
 * {@link PspWebhooks} (read by the webhook security chain and the controller). No verifier: the endpoint answers 404.
 */
@Configuration(proxyBeanMethods = false)
class PspWebhookConfiguration {

    @Bean
    PspWebhooks pspWebhooks(ObjectProvider<PspWebhookVerifier> verifiers) {
        return new PspWebhooks(verifiers.orderedStream().toList());
    }

    @Bean
    PspWebhookMetrics pspWebhookMetrics(MeterRegistry meterRegistry, PspWebhooks webhooks) {
        return new PspWebhookMetrics(meterRegistry, webhooks);
    }

    /**
     * {@code payment.psp.acquirer-b.webhook.enabled=true}. Fails the startup if the connector itself is disabled (its
     * payments could not be followed up), if a secret file is unreadable or invalid, or if a webhook secret equals the
     * request-signing secret: one leaked secret must not let anyone both call the acquirer as us and forge its
     * outcomes to us.
     */
    @Bean
    @ConditionalOnProperty(name = "payment.psp.acquirer-b.webhook.enabled", havingValue = "true")
    AcquirerBWebhookVerifier acquirerBWebhookVerifier(AcquirerBWebhookProperties webhook,
                                                      AcquirerBProperties acquirerB, Clock clock,
                                                      JsonMapper jsonMapper) {
        if (!acquirerB.enabled()) {
            throw new IllegalStateException(
                    "payment.psp.acquirer-b.webhook.enabled requires payment.psp.acquirer-b.enabled");
        }
        byte[] signing = acquirerB.readSigningSecret();
        List<byte[]> secrets = webhook.readSecrets();
        try {
            for (byte[] secret : secrets) {
                if (MessageDigest.isEqual(secret, signing)) {
                    throw new IllegalStateException("payment.psp.acquirer-b.webhook secrets must differ from the "
                            + "request-signing secret (payment.psp.acquirer-b.signing-secret-file)");
                }
            }
            return new AcquirerBWebhookVerifier(secrets, webhook.tolerance(), webhook.maxBodyBytes(), clock,
                    jsonMapper);
        } finally {
            // Copied into SecretKeySpecs: best effort, no second copy in heap.
            Arrays.fill(signing, (byte) 0);
            secrets.forEach(s -> Arrays.fill(s, (byte) 0));
        }
    }
}
