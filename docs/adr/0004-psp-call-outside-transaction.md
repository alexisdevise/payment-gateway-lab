# ADR-0004 — No DB transaction during PSP calls, optimistic locking

- Status: accepted
- Date: 2026-11-19, revised 2026-11-28 (pending follow-up operation)

## Context
A PSP call takes 200 ms to several seconds. Holding a DB transaction (and a row lock) during that time exhausts
the connection pool under load and blocks concurrent readers.

## Decision
Every use case follows the same three steps:
1. short transaction that records the **intent**, committed **before** the PSP call:
   - authorization: insert the payment as `INITIATED`;
   - capture / void / refund: claim a *pending operation* on the payment row (type, amount, refund key, start
     time), guarded by `@Version` + an explicit version check;
2. PSP call, no transaction, no lock;
3. short transaction: apply the result, clear the pending operation and append the journal row, guarded by the
   same version check.

The intent is the evidence to reconcile if we crash, or if the PSP answer is unknown (`Unavailable`): it is left in
place. A retry of the **same** request (same type, amount and refund key, hence the same PSP idempotency key)
resumes it; any other follow-up gets `409 operation_in_progress` until it is resolved.

Losing the claim race returns `409 concurrent_update` **before** the PSP is called; the client re-reads the payment.

## Consequences
- + Connection pool sized by DB work, not by PSP latency.
- + At most one follow-up per payment is in flight at the PSP. Before this revision the version check ran only
  after the PSP call, so two concurrent refunds with distinct keys could both be executed by the PSP while only
  one was recorded (`PaymentApiIntegrationTest.concurrent_refunds_never_pay_back_more_than_recorded`).
- − Follow-ups on one payment are serialized: a merchant back-office firing several refunds in parallel gets 409s
  and must retry them one after the other.
- − A payment whose PSP outcome stays unknown is blocked until a retry or a reconciliation job resolves it. That
  job (query the PSP by idempotency key for rows matched by `ix_payment_unresolved`) is not implemented yet.

## Rejected
- `SELECT ... FOR UPDATE` across the PSP call: simplest correctness, worst scalability.
- Outbox + async worker for PSP calls: right answer for capture/refund at scale, but the checkout flow needs a
  synchronous authorization answer. Possible evolution for back-office operations.
