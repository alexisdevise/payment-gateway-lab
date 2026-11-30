package com.alexis.payment.adapter.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

/** Row of psp_webhook_event (V4): insert-only, never updated. */
@Entity
@Table(name = "psp_webhook_event")
class PspWebhookEventEntity implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "psp_code", nullable = false, updatable = false)
    private String pspCode;

    @Column(name = "event_id", nullable = false, updatable = false)
    private String eventId;

    @Column(name = "received_at", nullable = false, updatable = false)
    private Instant receivedAt;

    @Column(name = "payment_id", updatable = false)
    private UUID paymentId;

    @Column(nullable = false, updatable = false)
    private String outcome;

    @Column(updatable = false)
    private String reason;

    protected PspWebhookEventEntity() {
    }

    PspWebhookEventEntity(String pspCode, String eventId, Instant receivedAt, UUID paymentId, String outcome,
                          String reason) {
        this.id = UUID.randomUUID();
        this.pspCode = pspCode;
        this.eventId = eventId;
        this.receivedAt = receivedAt;
        this.paymentId = paymentId;
        this.outcome = outcome;
        this.reason = reason;
    }

    @Override
    public UUID getId() {
        return id;
    }

    /** Always new: a plain INSERT (no merge, no SELECT first); a duplicate hits uq_psp_webhook_event. */
    @Override
    public boolean isNew() {
        return true;
    }
}
