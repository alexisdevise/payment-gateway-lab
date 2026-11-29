-- PSP account the authorization was sent on (see ADR-0004, 2026-11-29). Follow-ups and status lookups must go to
-- that account: with the merchant's CURRENT contract, a corrected merchant_account_ref would make a lookup answer
-- "not found" for an operation that does exist on the old account (real authorization expired, refund released and
-- sent again). Nullable: rows stored before this migration fall back to the current contract in the application.
ALTER TABLE payment_transaction
    ADD COLUMN psp_merchant_account_ref VARCHAR(128);

-- Best known value for existing rows: the contract they were routed with, as it stands at migration time.
UPDATE payment_transaction p
SET psp_merchant_account_ref = c.merchant_account_ref
FROM psp_contract c
WHERE c.merchant_id = p.merchant_id
  AND c.psp_code = p.psp_code
  AND p.psp_merchant_account_ref IS NULL;

-- Job metadata, not payment state: when the reconciliation job may look this payment up again at the PSP. Written by
-- a plain UPDATE that leaves version and updated_at alone, so it never makes a client retry lose its optimistic lock.
-- Without it, payments whose lookup gives nothing (PSP unavailable, no lookup endpoint, error) came back first on
-- every run and starved the newer ones.
ALTER TABLE payment_transaction
    ADD COLUMN next_lookup_at TIMESTAMPTZ;
