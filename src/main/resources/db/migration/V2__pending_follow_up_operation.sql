-- A capture / void / refund is claimed on the payment row BEFORE its PSP call (see ADR-0004, revised).
-- Claiming bumps the version, so concurrent follow-ups lose before reaching the PSP; a crash after the PSP answer
-- leaves the claim here as the evidence to reconcile.
ALTER TABLE payment_transaction
    ADD COLUMN pending_op_type         VARCHAR(16),
    ADD COLUMN pending_op_amount_minor BIGINT,
    ADD COLUMN pending_op_key          VARCHAR(128),
    ADD COLUMN pending_op_started_at   TIMESTAMPTZ,
    ADD CONSTRAINT ck_payment_pending_op CHECK (
        (pending_op_type IS NULL AND pending_op_amount_minor IS NULL AND pending_op_key IS NULL
            AND pending_op_started_at IS NULL)
        OR (pending_op_type IN ('CAPTURE', 'VOID', 'REFUND') AND pending_op_amount_minor > 0
            AND pending_op_started_at IS NOT NULL
            AND (pending_op_key IS NOT NULL) = (pending_op_type = 'REFUND'))
    );

-- Reconciliation scans: payments whose PSP outcome is unknown (authorization or follow-up).
CREATE INDEX ix_payment_unresolved ON payment_transaction (updated_at)
    WHERE status = 'INITIATED' OR pending_op_type IS NOT NULL;
