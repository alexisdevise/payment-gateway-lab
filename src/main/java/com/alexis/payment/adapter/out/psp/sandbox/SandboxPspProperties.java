package com.alexis.payment.adapter.out.psp.sandbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code payment.psp.sandbox.*} (documented in application.yml). Validated at startup: a bad value fails the boot,
 * not the first payment.
 *
 * @param mode           {@code simulated} (default: in-process {@link SimulatedSandboxPspApi}) or {@code http}
 *                       ({@link HttpSandboxPspApi}); the other parameters are only read in http mode
 * @param baseUrl        PSP API root; https required, plain http only for localhost / 127.0.0.1 (local stub)
 * @param connectTimeout TCP + TLS connection timeout: a sub-limit inside {@code read-timeout}
 * @param readTimeout    total deadline of one PSP call (Spring 7.1 starts it when the request is handed to the JDK
 *                       client: connect, send, headers and body all count). {@code connect-timeout + read-timeout}
 *                       must stay at most {@link #MAX_FRACTION_OF_MIN_AGE 1/4} of
 *                       {@code payment.reconciliation.min-age} (ADR-0004): the job must not replay a call still in
 *                       flight. The sum over-counts (connect is inside read), which only adds margin
 * @param apiKeyFile     file holding the PSP API key (config-tree style: a mounted Secret volume, one value per
 *                       file). Never an environment variable, never logged. Read once at startup: a rotation needs a
 *                       restart (rollout)
 */
@ConfigurationProperties(prefix = "payment.psp.sandbox")
public record SandboxPspProperties(@DefaultValue("simulated") Mode mode, URI baseUrl,
                                   @DefaultValue("2s") Duration connectTimeout,
                                   @DefaultValue("10s") Duration readTimeout, Path apiKeyFile) {

    /** {@code connect-timeout + read-timeout <= min-age / 4}. */
    public static final int MAX_FRACTION_OF_MIN_AGE = 4;

    private static final Pattern API_KEY = Pattern.compile("[!-~]{16,512}"); // 0x21..0x7E

    private static final Set<String> PLAIN_HTTP_HOSTS = Set.of("localhost", "127.0.0.1");

    public enum Mode { SIMULATED, HTTP }

    public SandboxPspProperties {
        Objects.requireNonNull(mode, "payment.psp.sandbox.mode");
        if (mode == Mode.HTTP) {
            requireValidBaseUrl(baseUrl);
            requirePositive(connectTimeout, "payment.psp.sandbox.connect-timeout");
            requirePositive(readTimeout, "payment.psp.sandbox.read-timeout");
            Objects.requireNonNull(apiKeyFile, "payment.psp.sandbox.api-key-file (required in http mode)");
        }
    }

    /** ADR-0004: a PSP call must end well before the reconciliation job may replay it. */
    public void requireCallTimeoutWellBelow(Duration reconciliationMinAge) {
        Duration callTimeout = connectTimeout.plus(readTimeout);
        if (callTimeout.multipliedBy(MAX_FRACTION_OF_MIN_AGE).compareTo(reconciliationMinAge) > 0) {
            throw new IllegalArgumentException("payment.psp.sandbox.connect-timeout + read-timeout (" + callTimeout
                    + ") must be at most 1/" + MAX_FRACTION_OF_MIN_AGE + " of payment.reconciliation.min-age ("
                    + reconciliationMinAge + ")");
        }
    }

    /**
     * File content, stripped (a mounted Secret often ends with a newline), then required to be
     * {@link #API_KEY 16..512 printable ASCII characters without spaces} (a header value; catches an empty, truncated
     * or wrong file). Error messages name the path only, never the content.
     */
    public String readApiKey() {
        String key;
        try {
            key = Files.readString(apiKeyFile, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException("payment.psp.sandbox.api-key-file is not readable: " + apiKeyFile, e);
        }
        if (!API_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("payment.psp.sandbox.api-key-file must hold 16..512 printable ASCII"
                    + " characters without spaces: " + apiKeyFile);
        }
        return key;
    }

    private static void requireValidBaseUrl(URI baseUrl) {
        Objects.requireNonNull(baseUrl, "payment.psp.sandbox.base-url (required in http mode)");
        String scheme = baseUrl.getScheme() == null ? "" : baseUrl.getScheme().toLowerCase(Locale.ROOT);
        String host = baseUrl.getHost() == null ? "" : baseUrl.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || baseUrl.getRawUserInfo() != null || baseUrl.getRawQuery() != null
                || baseUrl.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "payment.psp.sandbox.base-url must be an absolute URL with a host, no user info, query or fragment");
        }
        boolean https = scheme.equals("https");
        boolean localPlainHttp = scheme.equals("http") && PLAIN_HTTP_HOSTS.contains(host);
        if (!https && !localPlainHttp) {
            throw new IllegalArgumentException(
                    "payment.psp.sandbox.base-url must use https (plain http only for localhost / 127.0.0.1)");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
    }
}
