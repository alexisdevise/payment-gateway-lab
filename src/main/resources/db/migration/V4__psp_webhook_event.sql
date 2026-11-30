-- PSP webhook events already processed (docs/adr/0008): the de-duplication record. A PSP redelivers an event until it
-- gets a 2xx, and may deliver it twice anyway: (psp_code, event_id) is UNIQUE, the insert is the authority (two
-- concurrent deliveries: one inserts, the other hits the constraint), and it happens in the SAME transaction as the
-- payment update, so an event whose payment could not be saved is not marked processed.
-- No payload, no signature, no PSP text: only what is needed to de-duplicate and to audit what was done.
CREATE TABLE psp_webhook_event (
    id          UUID        PRIMARY KEY,
    psp_code    VARCHAR(32)  NOT NULL,
    event_id    VARCHAR(128) NOT NULL,
    received_at TIMESTAMPTZ  NOT NULL,
    -- Payment the event was matched to; NULL when none was (unknown reference or payment).
    payment_id  UUID         REFERENCES payment_transaction (id),
    outcome     VARCHAR(16)  NOT NULL,
    -- Bounded reason code of an IGNORED / CONFLICT event (HandlePspEventUseCase.Reason), NULL when APPLIED.
    reason      VARCHAR(64),
    CONSTRAINT uq_psp_webhook_event UNIQUE (psp_code, event_id),
    CONSTRAINT ck_psp_webhook_event_outcome CHECK (outcome IN ('APPLIED', 'IGNORED', 'CONFLICT')),
    CONSTRAINT ck_psp_webhook_event_reason CHECK (reason IS NULL OR reason ~ '^[a-z_]{1,64}$'),
    CONSTRAINT ck_psp_webhook_event_id CHECK (event_id ~ '^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$')
);

-- Audit: every event received for a payment (support, conflict investigation).
CREATE INDEX ix_psp_webhook_event_payment ON psp_webhook_event (payment_id) WHERE payment_id IS NOT NULL;
