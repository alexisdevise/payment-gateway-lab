package com.alexis.payment.config;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Profile {@code local} is the laptop profile: demo PSP contracts (Flyway seed), dev CORS, API keys, human-readable
 * logs. It must never run where real consumers or data are. Two refusals, checked at startup in every mode:
 * <ul>
 *   <li>{@code local} together with {@code azure}: a mistaken profile list would switch the AKS pods to API keys and
 *       the demo seed;</li>
 *   <li>{@code local} inside a Kubernetes pod ({@code KUBERNETES_SERVICE_HOST} is set by the kubelet) unless
 *       {@code payment.allow-local-on-k8s=true} says it is on purpose (the kind manifest of the lab sets it).</li>
 * </ul>
 */
final class LocalProfileGuard {

    static final String ALLOW_PROPERTY = "payment.allow-local-on-k8s";

    private LocalProfileGuard() {
    }

    static void requireSafe(Environment environment) {
        if (!environment.acceptsProfiles(Profiles.of(PaymentConfiguration.LOCAL_PROFILE))) {
            return;
        }
        if (environment.acceptsProfiles(Profiles.of("azure"))) {
            throw new IllegalStateException("profiles local and azure must not be active together "
                    + "(local = demo data and API keys, laptop only)");
        }
        if (environment.getProperty("KUBERNETES_SERVICE_HOST") != null
                && !environment.getProperty(ALLOW_PROPERTY, Boolean.class, false)) {
            throw new IllegalStateException("profile local refused on Kubernetes (KUBERNETES_SERVICE_HOST is set): "
                    + "set " + ALLOW_PROPERTY + "=true only for a laptop cluster such as kind");
        }
    }
}
