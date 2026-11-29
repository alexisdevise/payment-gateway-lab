package com.alexis.payment.adapter.out.psp;

import com.alexis.payment.domain.port.out.PspAdapterPort;

/** One implementation per PSP (Stripe, Adyen, ...). {@link RoutingPspAdapter} dispatches by {@link #pspCode()}. */
public interface PspConnector extends PspAdapterPort {

    /**
     * Decline reason of an authorization rejected by the connector itself, before any PSP call: the consumer payload
     * could not be decrypted or mapped (unknown or removed key, tampered ciphertext, invalid JSON).
     */
    String INVALID_CONSUMER_PAYLOAD = "invalid_consumer_payload";

    String pspCode();
}
