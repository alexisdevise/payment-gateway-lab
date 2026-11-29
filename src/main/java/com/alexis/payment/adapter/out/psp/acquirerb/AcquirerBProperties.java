package com.alexis.payment.adapter.out.psp.acquirerb;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * {@code payment.psp.acquirer-b.*} (documented in application.yml). Validated at startup when {@code enabled}: a bad
 * value fails the boot, not the first payment. Same rules as {@code payment.psp.sandbox.*} in http mode (duplicated on
 * purpose, see ADR-0007).
 *
 * @param enabled           {@code false} by default: no connector, no bean, no network. With a contract routed to
 *                          {@value AcquirerBPspConnector#PSP_CODE} and no connector, {@code RoutingPspAdapter} throws:
 *                          the API answers 500 {@code internal_error}, an authorization stays INITIATED (reported as
 *                          ERROR by every reconciliation run); it is never routed to another PSP
 * @param baseUrl           acquirer API root, host only (no path: the client adds {@code /v2/...} itself, a
 *                          {@code /v2} here would call {@code /v2/v2/...}); https required, plain http only for
 *                          localhost / 127.0.0.1 (local stub)
 * @param connectTimeout    TCP + TLS connection timeout: a sub-limit inside {@code read-timeout}
 * @param readTimeout       total deadline of one call. {@code connect-timeout + read-timeout} must stay at most
 *                          {@link #MAX_FRACTION_OF_MIN_AGE 1/4} of {@code payment.reconciliation.min-age} (ADR-0004)
 * @param signingSecretFile file holding the HMAC-SHA256 signing secret (config-tree style: a mounted Secret volume).
 *                          Never an environment variable, never logged. Read once at startup: a rotation needs a
 *                          restart (rollout)
 */
@ConfigurationProperties(prefix = "payment.psp.acquirer-b")
public record AcquirerBProperties(@DefaultValue("false") boolean enabled, URI baseUrl,
                                  @DefaultValue("2s") Duration connectTimeout,
                                  @DefaultValue("10s") Duration readTimeout, Path signingSecretFile) {

    /** {@code connect-timeout + read-timeout <= min-age / 4}. */
    public static final int MAX_FRACTION_OF_MIN_AGE = 4;

    /** 32..512 printable ASCII without spaces: at least 256 bits for a random secret, catches an empty file. */
    static final int MIN_SECRET_LENGTH = 32;
    static final int MAX_SECRET_LENGTH = 512;

    private static final Set<String> PLAIN_HTTP_HOSTS = Set.of("localhost", "127.0.0.1");

    public AcquirerBProperties {
        if (enabled) {
            requireValidBaseUrl(baseUrl);
            requirePositive(connectTimeout, "payment.psp.acquirer-b.connect-timeout");
            requirePositive(readTimeout, "payment.psp.acquirer-b.read-timeout");
            if (signingSecretFile == null) {
                throw new IllegalArgumentException(
                        "payment.psp.acquirer-b.signing-secret-file is required when enabled");
            }
        }
    }

    /** ADR-0004: a PSP call must end well before the reconciliation job may replay it. */
    public void requireCallTimeoutWellBelow(Duration reconciliationMinAge) {
        Duration callTimeout = connectTimeout.plus(readTimeout);
        if (callTimeout.multipliedBy(MAX_FRACTION_OF_MIN_AGE).compareTo(reconciliationMinAge) > 0) {
            throw new IllegalArgumentException("payment.psp.acquirer-b.connect-timeout + read-timeout (" + callTimeout
                    + ") must be at most 1/" + MAX_FRACTION_OF_MIN_AGE + " of payment.reconciliation.min-age ("
                    + reconciliationMinAge + ")");
        }
    }

    /**
     * File content as bytes (never a String: the caller wipes the array once the key is built, best effort), stripped
     * of leading / trailing ASCII whitespace (a mounted Secret often ends with a newline), then required to be
     * {@value #MIN_SECRET_LENGTH}..{@value #MAX_SECRET_LENGTH} printable ASCII bytes without spaces (0x21..0x7E).
     * Error messages name the path only, never the content.
     */
    public byte[] readSigningSecret() {
        byte[] raw;
        try {
            raw = Files.readAllBytes(signingSecretFile);
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "payment.psp.acquirer-b.signing-secret-file is not readable: " + signingSecretFile, e);
        }
        try {
            int from = 0;
            int to = raw.length;
            while (from < to && isAsciiWhitespace(raw[from])) {
                from++;
            }
            while (to > from && isAsciiWhitespace(raw[to - 1])) {
                to--;
            }
            boolean valid = to - from >= MIN_SECRET_LENGTH && to - from <= MAX_SECRET_LENGTH;
            for (int i = from; valid && i < to; i++) {
                valid = raw[i] >= 0x21 && raw[i] <= 0x7E;
            }
            if (!valid) {
                throw new IllegalArgumentException("payment.psp.acquirer-b.signing-secret-file must hold "
                        + MIN_SECRET_LENGTH + ".." + MAX_SECRET_LENGTH + " printable ASCII characters without spaces: "
                        + signingSecretFile);
            }
            return Arrays.copyOfRange(raw, from, to);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    private static boolean isAsciiWhitespace(byte b) {
        return b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D || b == 0x0C; // space, tab, LF, CR, FF
    }

    private static void requireValidBaseUrl(URI baseUrl) {
        if (baseUrl == null) {
            throw new IllegalArgumentException("payment.psp.acquirer-b.base-url is required when enabled");
        }
        String scheme = baseUrl.getScheme() == null ? "" : baseUrl.getScheme().toLowerCase(Locale.ROOT);
        String host = baseUrl.getHost() == null ? "" : baseUrl.getHost().toLowerCase(Locale.ROOT);
        String path = baseUrl.getRawPath() == null ? "" : baseUrl.getRawPath();
        if (host.isEmpty() || baseUrl.getRawUserInfo() != null || baseUrl.getRawQuery() != null
                || baseUrl.getRawFragment() != null || !(path.isEmpty() || path.equals("/"))) {
            throw new IllegalArgumentException("payment.psp.acquirer-b.base-url must be an absolute URL with a host"
                    + " and no path (the client adds /v2), no user info, query or fragment");
        }
        boolean https = scheme.equals("https");
        boolean localPlainHttp = scheme.equals("http") && PLAIN_HTTP_HOSTS.contains(host);
        if (!https && !localPlainHttp) {
            throw new IllegalArgumentException(
                    "payment.psp.acquirer-b.base-url must use https (plain http only for localhost / 127.0.0.1)");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
    }
}
