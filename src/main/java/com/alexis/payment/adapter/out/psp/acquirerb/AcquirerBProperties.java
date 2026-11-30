package com.alexis.payment.adapter.out.psp.acquirerb;

import com.alexis.payment.adapter.psp.SecretFiles;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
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
     * The signing secret, read with the rules of {@link SecretFiles#readHmacSecret} (32..512 printable ASCII without
     * spaces, surrounding whitespace stripped). The caller wipes the array once the key is built.
     */
    public byte[] readSigningSecret() {
        return SecretFiles.readHmacSecret(signingSecretFile, "payment.psp.acquirer-b.signing-secret-file");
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
