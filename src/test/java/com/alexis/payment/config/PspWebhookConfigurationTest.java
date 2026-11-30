package com.alexis.payment.config;

import com.alexis.payment.adapter.in.web.webhook.acquirerb.AcquirerBWebhookProperties;
import com.alexis.payment.adapter.out.psp.acquirerb.AcquirerBProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The startup guards of the acquirer_b webhook verifier (docs/adr/0008), never echoing a secret. */
class PspWebhookConfigurationTest {

    private static final String SIGNING = "acqb-test-signing-secret-0123456789abcdef";
    private static final String WEBHOOK = "acqb-test-webhook-secret-0123456789abcdef";
    private static final String PREVIOUS = "acqb-test-webhook-previous-secret-0123456789";

    @TempDir
    Path dir;

    private final PspWebhookConfiguration configuration = new PspWebhookConfiguration();

    @Test
    void webhooks_need_the_acquirer_b_connector() throws IOException {
        AcquirerBProperties disabled = new AcquirerBProperties(false, null, Duration.ofSeconds(2),
                Duration.ofSeconds(10), null);

        assertThatThrownBy(() -> build(webhook(file("w", WEBHOOK), null), disabled))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires payment.psp.acquirer-b.enabled");
    }

    @Test
    void a_webhook_secret_equal_to_the_signing_secret_is_refused_without_its_value() throws IOException {
        AcquirerBProperties acquirerB = acquirerB(file("s", SIGNING + "\n"));

        for (AcquirerBWebhookProperties webhook : new AcquirerBWebhookProperties[]{
                webhook(file("current", SIGNING), null),
                webhook(file("current2", WEBHOOK), file("previous", SIGNING))}) {
            assertThatThrownBy(() -> build(webhook, acquirerB)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("must differ from the request-signing secret")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(SIGNING, WEBHOOK));
        }
    }

    @Test
    void distinct_secrets_build_the_verifier() throws IOException {
        assertThat(build(webhook(file("w", WEBHOOK), file("p", PREVIOUS)), acquirerB(file("s", SIGNING))))
                .isNotNull();
    }

    private Object build(AcquirerBWebhookProperties webhook, AcquirerBProperties acquirerB) {
        return configuration.acquirerBWebhookVerifier(webhook, acquirerB, Clock.systemUTC(),
                JsonMapper.builder().build());
    }

    private static AcquirerBProperties acquirerB(Path signing) {
        return new AcquirerBProperties(true, URI.create("https://api.example.com"), Duration.ofSeconds(2),
                Duration.ofSeconds(10), signing);
    }

    private static AcquirerBWebhookProperties webhook(Path secret, Path previous) {
        return new AcquirerBWebhookProperties(true, secret, previous, Duration.ofMinutes(5), DataSize.ofKilobytes(64));
    }

    private Path file(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content, StandardCharsets.US_ASCII);
    }
}
