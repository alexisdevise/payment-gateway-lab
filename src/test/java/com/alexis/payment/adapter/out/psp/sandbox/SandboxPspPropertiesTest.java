package com.alexis.payment.adapter.out.psp.sandbox;

import com.alexis.payment.adapter.out.psp.sandbox.SandboxPspProperties.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Startup validation of {@code payment.psp.sandbox.*}: a wrong value fails the boot, not the first payment. */
class SandboxPspPropertiesTest {

    private static final Duration TWO_S = Duration.ofSeconds(2);
    private static final Duration TEN_S = Duration.ofSeconds(10);

    @TempDir
    Path dir;

    @Test
    void simulated_mode_needs_nothing_else() {
        assertThatCode(() -> new SandboxPspProperties(Mode.SIMULATED, null, null, null, null))
                .doesNotThrowAnyException();
    }

    @Test
    void http_mode_requires_https_except_for_localhost() {
        Path key = dir.resolve("key");
        assertThatCode(() -> http("https://psp.example.com/v1", key)).doesNotThrowAnyException();
        assertThatCode(() -> http("http://localhost:8089", key)).doesNotThrowAnyException();
        assertThatCode(() -> http("http://127.0.0.1:8089", key)).doesNotThrowAnyException();

        for (String url : new String[]{"http://psp.example.com", "http://localhost.example.com", "ftp://localhost",
                "https://user:pw@psp.example.com", "https://psp.example.com?x=1", "/relative"}) {
            assertThatThrownBy(() -> http(url, key)).as(url).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("base-url");
        }
        assertThatThrownBy(() -> new SandboxPspProperties(Mode.HTTP, null, TWO_S, TEN_S, key))
                .hasMessageContaining("base-url");
    }

    @Test
    void http_mode_requires_positive_timeouts_and_a_key_file() {
        URI url = URI.create("https://psp.example.com");
        Path key = dir.resolve("key");
        assertThatThrownBy(() -> new SandboxPspProperties(Mode.HTTP, url, Duration.ZERO, TEN_S, key))
                .hasMessageContaining("connect-timeout");
        assertThatThrownBy(() -> new SandboxPspProperties(Mode.HTTP, url, TWO_S, Duration.ofSeconds(-1), key))
                .hasMessageContaining("read-timeout");
        assertThatThrownBy(() -> new SandboxPspProperties(Mode.HTTP, url, TWO_S, TEN_S, null))
                .hasMessageContaining("api-key-file");
    }

    @Test
    void call_timeout_must_stay_at_most_a_quarter_of_the_reconciliation_min_age() {
        var properties = new SandboxPspProperties(Mode.HTTP, URI.create("https://psp.example.com"),
                Duration.ofSeconds(15), Duration.ofSeconds(60), dir.resolve("key"));

        assertThatCode(() -> properties.requireCallTimeoutWellBelow(Duration.ofMinutes(5)))   // 75 s = 300 s / 4
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> properties.requireCallTimeoutWellBelow(Duration.ofSeconds(299)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("min-age");
    }

    @Test
    void api_key_is_read_stripped_and_never_quoted_in_errors() throws IOException {
        Path key = Files.writeString(dir.resolve("key"), "  secret-psp-key-77\n");
        assertThat(http("https://psp.example.com", key).readApiKey()).isEqualTo("secret-psp-key-77");

        for (String bad : new String[]{" \n", "short-key-15chr", "has a space in the middle of it",
                "tab\tinside-the-key-value", "non-ascii-key-valué-1234", "x".repeat(513)}) {
            Path file = Files.writeString(dir.resolve("bad"), bad, StandardCharsets.UTF_8);
            var thrown = assertThatThrownBy(() -> http("https://psp.example.com", file).readApiKey()).as(bad)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("16..512 printable ASCII").hasMessageContaining(file.toString());
            if (!bad.isBlank()) {
                thrown.hasMessageNotContaining(bad.strip());
            }
        }
        Path longest = Files.writeString(dir.resolve("longest"), "k".repeat(512));
        assertThat(http("https://psp.example.com", longest).readApiKey()).hasSize(512);
        assertThatThrownBy(() -> http("https://psp.example.com", dir.resolve("missing")).readApiKey())
                .hasMessageContaining("not readable").hasMessageNotContaining("secret-psp-key-77");
    }

    private static SandboxPspProperties http(String url, Path keyFile) {
        return new SandboxPspProperties(Mode.HTTP, URI.create(url), TWO_S, TEN_S, keyFile);
    }
}
