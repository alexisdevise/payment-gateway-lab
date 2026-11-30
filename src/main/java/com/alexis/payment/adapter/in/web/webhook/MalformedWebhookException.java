package com.alexis.payment.adapter.in.web.webhook;

/**
 * A correctly signed body we cannot map to an event (bad JSON, missing or invalid field). The message names the field
 * only, never a value: it is returned in the 400 and logged.
 */
public class MalformedWebhookException extends RuntimeException {

    public MalformedWebhookException(String message) {
        super(message);
    }

    public MalformedWebhookException(String message, Throwable cause) {
        super(message, cause);
    }
}
