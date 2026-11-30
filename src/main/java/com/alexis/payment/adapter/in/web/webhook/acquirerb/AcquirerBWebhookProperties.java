package com.alexis.payment.adapter.in.web.webhook.acquirerb;

import com.alexis.payment.adapter.psp.SecretFiles;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@code payment.psp.acquirer-b.webhook.*} (documented in application.yml, docs/adr/0008). Validated at startup when
 * {@code enabled}.
 *
 * @param enabled            {@code false} by default: {@code /api/v1/psp/acquirer_b/webhooks} answers 404. Requires
 *                           {@code payment.psp.acquirer-b.enabled} (checked when the verifier is built)
 * @param secretFile         file holding the current webhook secret (mounted Secret, same rules as the signing secret,
 *                           see {@link SecretFiles}); must differ from the request-signing secret
 * @param previousSecretFile optional: the secret being rotated out, still accepted until removed (rotation without a
 *                           window where the PSP's signatures fail)
 * @param tolerance          largest gap between the signed timestamp and our clock, in both directions (replay of an
 *                           old delivery, or a timestamp in the future). 1 s .. 15 min
 * @param maxBodySize        largest body read; a larger one is refused with 413 before any signature or JSON work.
 *                           1 KB .. 1 MB
 */
@ConfigurationProperties(prefix = "payment.psp.acquirer-b.webhook")
public record AcquirerBWebhookProperties(@DefaultValue("false") boolean enabled, Path secretFile,
                                         Path previousSecretFile, @DefaultValue("5m") Duration tolerance,
                                         @DefaultValue("64KB") DataSize maxBodySize) {

    static final Duration MAX_TOLERANCE = Duration.ofMinutes(15);
    static final DataSize MIN_BODY = DataSize.ofKilobytes(1);
    static final DataSize MAX_BODY = DataSize.ofMegabytes(1);

    public AcquirerBWebhookProperties {
        if (enabled) {
            if (secretFile == null) {
                throw new IllegalArgumentException("payment.psp.acquirer-b.webhook.secret-file is required when enabled");
            }
            if (tolerance == null || tolerance.compareTo(Duration.ofSeconds(1)) < 0
                    || tolerance.compareTo(MAX_TOLERANCE) > 0) {
                throw new IllegalArgumentException("payment.psp.acquirer-b.webhook.tolerance must be 1s..15m");
            }
            if (maxBodySize == null || maxBodySize.compareTo(MIN_BODY) < 0 || maxBodySize.compareTo(MAX_BODY) > 0) {
                throw new IllegalArgumentException("payment.psp.acquirer-b.webhook.max-body-size must be 1KB..1MB");
            }
        }
    }

    /**
     * Current secret first, then the previous one if configured. The caller wipes the arrays once the keys are built.
     * Two equal secrets are refused (a rotation that changed nothing).
     */
    public List<byte[]> readSecrets() {
        List<byte[]> secrets = new ArrayList<>();
        secrets.add(SecretFiles.readHmacSecret(secretFile, "payment.psp.acquirer-b.webhook.secret-file"));
        if (previousSecretFile != null) {
            byte[] previous = SecretFiles.readHmacSecret(previousSecretFile,
                    "payment.psp.acquirer-b.webhook.previous-secret-file");
            if (MessageDigest.isEqual(previous, secrets.getFirst())) {
                Arrays.fill(previous, (byte) 0);
                secrets.forEach(s -> Arrays.fill(s, (byte) 0));
                throw new IllegalArgumentException("payment.psp.acquirer-b.webhook.previous-secret-file holds the same"
                        + " secret as secret-file");
            }
            secrets.add(previous);
        }
        return secrets;
    }

    public int maxBodyBytes() {
        return Math.toIntExact(maxBodySize.toBytes());
    }
}
