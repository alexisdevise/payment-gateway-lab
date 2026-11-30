package com.alexis.payment.adapter.in.web.webhook.acquirerb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AcquirerBWebhookPropertiesTest {

    @TempDir
    Path dir;

    @Test
    void disabled_needs_nothing() {
        assertThat(new AcquirerBWebhookProperties(false, null, null, null, null).enabled()).isFalse();
    }

    @Test
    void enabled_requires_a_secret_file_and_sane_bounds() {
        Path file = dir.resolve("s");
        assertThatThrownBy(() -> props(null, null, Duration.ofMinutes(5), DataSize.ofKilobytes(64)))
                .hasMessageContaining("secret-file is required");
        assertThatThrownBy(() -> props(file, null, Duration.ZERO, DataSize.ofKilobytes(64)))
                .hasMessageContaining("tolerance");
        assertThatThrownBy(() -> props(file, null, Duration.ofMinutes(16), DataSize.ofKilobytes(64)))
                .hasMessageContaining("tolerance");
        assertThatThrownBy(() -> props(file, null, Duration.ofMinutes(5), DataSize.ofMegabytes(2)))
                .hasMessageContaining("max-body-size");
        assertThatThrownBy(() -> props(file, null, Duration.ofMinutes(5), DataSize.ofBytes(10)))
                .hasMessageContaining("max-body-size");
    }

    @Test
    void reads_the_current_then_the_previous_secret() throws IOException {
        Path current = write("current", AcquirerBWebhookVerifierTest.SECRET + "\n");
        Path previous = write("previous", AcquirerBWebhookVerifierTest.PREVIOUS_SECRET);

        assertThat(props(current, previous, Duration.ofMinutes(5), DataSize.ofKilobytes(64)).readSecrets())
                .extracting(b -> new String(b, StandardCharsets.US_ASCII))
                .containsExactly(AcquirerBWebhookVerifierTest.SECRET, AcquirerBWebhookVerifierTest.PREVIOUS_SECRET);
        assertThat(props(current, null, Duration.ofMinutes(5), DataSize.ofKilobytes(64)).readSecrets()).hasSize(1);
    }

    @Test
    void a_previous_secret_equal_to_the_current_one_or_a_short_secret_is_refused_without_its_value()
            throws IOException {
        Path current = write("current", AcquirerBWebhookVerifierTest.SECRET);
        Path same = write("same", AcquirerBWebhookVerifierTest.SECRET + "\n");
        Path shortOne = write("short", "too-short");

        assertThatThrownBy(() -> props(current, same, Duration.ofMinutes(5), DataSize.ofKilobytes(64)).readSecrets())
                .hasMessageContaining("previous-secret-file holds the same secret")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(AcquirerBWebhookVerifierTest.SECRET));
        assertThatThrownBy(() -> props(shortOne, null, Duration.ofMinutes(5), DataSize.ofKilobytes(64)).readSecrets())
                .hasMessageContaining("webhook.secret-file must hold 32..512")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("too-short"));
    }

    private static AcquirerBWebhookProperties props(Path secret, Path previous, Duration tolerance, DataSize max) {
        return new AcquirerBWebhookProperties(true, secret, previous, tolerance, max);
    }

    private Path write(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content, StandardCharsets.US_ASCII);
    }
}
