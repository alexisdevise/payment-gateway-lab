package com.alexis.payment.domain.port.out;

import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DuplicatePspEventException;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentTransaction;

import java.time.Instant;
import java.util.Objects;

/**
 * Processed PSP webhook events (table psp_webhook_event): the de-duplication record. Holds no payload, no PSP text:
 * PSP code, event id, when, which payment, what was done and why.
 */
public interface PspEventLogPort {

    /** Cheap pre-check; {@link #record} stays the authority (unique constraint), for concurrent deliveries. */
    boolean exists(String pspCode, String eventId);

    /**
     * Records the event and, when {@code changedPayment} is not null, saves it like
     * {@link PaymentRepositoryPort#update} (version check, journal appended), in ONE database transaction: either both
     * are stored or neither, so an event whose payment could not be saved is not marked processed and is applied on
     * redelivery.
     *
     * @throws DuplicatePspEventException       the event id was recorded meanwhile (concurrent delivery): nothing saved
     * @throws ConcurrentPaymentUpdateException the payment changed since it was loaded: nothing saved
     */
    void record(ProcessedEvent event, PaymentTransaction changedPayment);

    /**
     * @param paymentId null when no payment matched
     * @param outcome   APPLIED, IGNORED or CONFLICT
     * @param reason    bounded reason code, null for APPLIED
     */
    record ProcessedEvent(String pspCode, String eventId, PaymentId paymentId, String outcome, String reason,
                          Instant receivedAt) {
        public ProcessedEvent {
            Objects.requireNonNull(pspCode, "pspCode");
            Objects.requireNonNull(eventId, "eventId");
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(receivedAt, "receivedAt");
        }
    }
}
