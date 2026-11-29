package com.alexis.payment.adapter.out.psp.acquirerb;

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

/** Startup validation of {@code payment.psp.acquirer-b.*}: a wrong value fails the boot, not the first payment. */
class AcquirerBPropertiesTest {

    private static final Duration TWO_S = Duration.ofSeconds(2);
    private static final Duration TEN_S = Duration.ofSeconds(10);
    private static final String SECRET = "s".repeat(32);

    @TempDir
    Path dir;

    @Test
    void disabled_needs_nothing_else() {
        assertThatCode(() -> new AcquirerBProperties(false, null, null, null, null)).doesNotThrowAnyException();
    }

    @Test
    void enabled_requires_https_except_for_localhost() {
        Path secret = dir.resolve("secret");
        assertThatCode(() -> enabled("https://api.acquirer-b.example.com", secret)).doesNotThrowAnyException();
        assertThatCode(() -> enabled("https://api.acquirer-b.example.com/", secret)).doesNotThrowAnyException();
        assertThatCode(() -> enabled("http://localhost:8089", secret)).doesNotThrowAnyException();
        assertThatCode(() -> enabled("http://127.0.0.1:8089", secret)).doesNotThrowAnyException();

        for (String url : new String[]{"http://api.acquirer-b.example.com", "http://localhost.example.com",
                "ftp://localhost", "https://user:pw@api.example.com", "https://api.example.com?x=1",
                "https://api.example.com#f", "/relative", "https://api.acquirer-b.example.com/v2",
                "https://api.example.com/v2/", "https://api.example.com//"}) {
            assertThatThrownBy(() -> enabled(url, secret)).as(url).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("base-url");
        }
        assertThatThrownBy(() -> new AcquirerBProperties(true, null, TWO_S, TEN_S, secret))
                .hasMessageContaining("base-url");
    }

    @Test
    void enabled_requires_positive_timeouts_and_a_secret_file() {
        URI url = URI.create("https://api.example.com");
        Path secret = dir.resolve("secret");
        assertThatThrownBy(() -> new AcquirerBProperties(true, url, Duration.ZERO, TEN_S, secret))
                .hasMessageContaining("connect-timeout");
        assertThatThrownBy(() -> new AcquirerBProperties(true, url, TWO_S, Duration.ofSeconds(-1), secret))
                .hasMessageContaining("read-timeout");
        assertThatThrownBy(() -> new AcquirerBProperties(true, url, TWO_S, TEN_S, null))
                .hasMessageContaining("signing-secret-file");
    }

    @Test
    void call_timeout_must_stay_within_a_quarter_of_the_reconciliation_min_age() {
        var properties = enabled("https://api.example.com", dir.resolve("secret"));

        assertThatCode(() -> properties.requireCallTimeoutWellBelow(Duration.ofSeconds(48))).doesNotThrowAnyException();
        assertThatThrownBy(() -> properties.requireCallTimeoutWellBelow(Duration.ofSeconds(47)))
                .hasMessageContaining("1/4 of payment.reconciliation.min-age");
    }

    @Test
    void secret_is_read_stripped_and_checked_without_echoing_it() throws IOException {
        Path file = Files.writeString(dir.resolve("secret"), SECRET + "\n", StandardCharsets.UTF_8);
        assertThat(enabled("https://api.example.com", file).readSigningSecret())
                .isEqualTo(SECRET.getBytes(StandardCharsets.US_ASCII));

        for (String bad : new String[]{"", "short-secret", "s".repeat(31), "with space " + "s".repeat(32),
                "s".repeat(513), "é".repeat(32)}) {
            Files.writeString(file, bad, StandardCharsets.UTF_8);
            assertThatThrownBy(() -> enabled("https://api.example.com", file).readSigningSecret())
                    .as("[%s]", bad.length() > 20 ? bad.substring(0, 20) : bad)
                    .hasMessageContaining("signing-secret-file")
                    .satisfies(e -> {
                        if (!bad.isEmpty()) {
                            assertThat(e.getMessage()).doesNotContain(bad);
                        }
                    });
        }
        assertThatThrownBy(() -> enabled("https://api.example.com", dir.resolve("missing")).readSigningSecret())
                .hasMessageContaining("not readable");
    }

    private static AcquirerBProperties enabled(String url, Path secret) {
        return new AcquirerBProperties(true, URI.create(url), TWO_S, TEN_S, secret);
    }
}
