package com.alexis.payment.adapter.in.web.webhook;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The PSPs whose webhooks are enabled, by PSP code. Empty when none is: the endpoint then answers 404 to everyone. */
public final class PspWebhooks {

    private final Map<String, PspWebhookVerifier> byPspCode;

    public PspWebhooks(List<PspWebhookVerifier> verifiers) {
        Map<String, PspWebhookVerifier> map = new LinkedHashMap<>();
        for (PspWebhookVerifier verifier : verifiers) {
            if (map.put(verifier.pspCode(), verifier) != null) {
                throw new IllegalStateException("Two webhook verifiers for PSP " + verifier.pspCode());
            }
        }
        this.byPspCode = Map.copyOf(map);
    }

    public Optional<PspWebhookVerifier> find(String pspCode) {
        return pspCode == null ? Optional.empty() : Optional.ofNullable(byPspCode.get(pspCode));
    }

    public Collection<String> pspCodes() {
        return byPspCode.keySet();
    }
}
