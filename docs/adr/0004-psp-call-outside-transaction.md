# ADR-0004 — No DB transaction during PSP calls, optimistic locking

- Status: accepted
- Date: 2026-11-19, revised 2026-11-28 (pending follow-up operation, then reconciliation job), 2026-11-29
  (PSP status lookup)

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
- − A payment whose PSP outcome stays unknown is blocked until a retry or the reconciliation job resolves it
  (below): up to `min-age` + `fixed-delay` (about 6 min with the defaults) when the client never retries.

## Reconciliation job (revision 2026-11-28)

### Context
If the client never retries, an `INITIATED` payment or a claimed follow-up stays unresolved forever, and a claimed
follow-up blocks every other follow-up on that payment.

### Decision
`ReconciliationService` (application layer, port `ReconcilePaymentsUseCase`), triggered by
`ReconciliationScheduler` (inbound adapter, `@Scheduled`) on every replica:
1. loads at most `batch-size` unresolved payments (`status = 'INITIATED' OR pending_op_type IS NOT NULL`, the
   predicate of `ix_payment_unresolved`), all merchants, with `now - max-age < updated_at <= now - min-age`,
   oldest `updated_at` first;
2. **replays the very same PSP request with the same PSP idempotency key** as the first attempt
   (`<id>:authorize`, `<id>:capture:<amount>`, `<id>:void`, `<id>:refund:<client key>`). No new port method: a PSP
   that de-duplicates on its idempotency key returns the result it already produced, or executes the request if it
   never received it, exactly what a client retry does. Request building and result handling are shared with
   `PaymentService` in `PspCalls`, so the two paths cannot drift apart;
3. applies the answer through the usual domain transitions: Approved -> `markAuthorized` / `capture` /
   `voidAuthorization` / `refund`; Declined -> `markAuthorizationDeclined` (payment `FAILED`) or
   `recordDeclinedOperation` (journaled, claim released, state unchanged); Unavailable -> **nothing written**
   (no version bump, `updated_at` unchanged), the next run tries again;
4. saves with the version loaded **before** the PSP call.

What is never replayed:
- **`min-age`** (default 5 min): a payment touched recently may still have a request in flight. It must stay well
  above the PSP call timeout. Breaking it is not a correctness problem (same key, optimistic lock), only a
  `409 concurrent_update` for the slow client.
- **`max-age`** (default 24 h), counted from the **first** PSP attempt (`created_at` for an authorization,
  `pending_op_started_at` for a follow-up; `updated_at` moves on every client retry): past the PSP's
  idempotency-key retention a replay could execute the operation a second time (a second refund). Such payments
  are never sent to the PSP again: they get a **status lookup** instead (below). `max-age` must be set below the
  retention of every PSP in use.
- INITIATED authorizations are replayed like follow-ups (the encrypted payload is stored, the connector decrypts
  it in memory as on the first call). A late approval is acceptable: the consumer sees it with `GET`, the merchant
  voids it if the order was abandoned, otherwise the authorization expires at the PSP.

Status lookup past `max-age` (revision 2026-11-29): `PspAdapterPort.lookup(contract, pspIdempotencyKey)` asks the PSP
what it did with the key of the first attempt, without sending the request again. The answer is a sealed
`PspLookup`:
- `Found(Approved | Declined)`: applied through the same transitions as a replayed answer (`PspCalls` shares the
  code), resolution `APPROVED` / `DECLINED`;
- `NotFound`: the PSP states it never processed the request. An authorization becomes `FAILED` with
  `reconciliation_timeout` (`PaymentTransaction.expireAuthorization`): no money can be held on the card. A
  follow-up claim is released and journaled as failed with the same code (`abandonPendingOperation`), the payment
  state is unchanged and the merchant can send a new capture / void / refund (a refund needs a new key: the old
  one is journaled). Resolution `EXPIRED`;
- `Unavailable`: nothing written, asked again on the next run (`UNAVAILABLE`);
- `Unsupported`: the PSP has no lookup endpoint, the payment is reported as `MANUAL_REVIEW` (WARN log) on every
  run until a human resolves it with the PSP back office, as before this revision.

A connector may answer `NotFound` only when the PSP says so from a record it keeps for good (its payment search by
merchant reference, set to the same key), never from its idempotency cache, which expires: a wrong `NotFound` on an
authorization hides money held on the customer's card. The sandbox PSP answers from its records, kept forever.
The lookup is saved with the version loaded before it, like a replay: a concurrent client retry or replica wins.

Concurrency between replicas, and with client retries, relies on the existing optimistic lock only:
- two replicas loading the same payment both replay the PSP call with the same key: the PSP gives both the same
  result and executes the operation at most once;
- both then save with the version they loaded: one wins, the other gets `ConcurrentPaymentUpdateException` and
  skips that payment (`CONCURRENT_UPDATE`); a client retry racing with the job ends the same way;
- the job claims nothing of its own (no extra version bump before the PSP call). A claim would only save a
  duplicate, idempotent PSP call, at the cost of one more write per payment and per run, and it would make a
  concurrent client retry fail with 409 for nothing. No leader election, no lock table;
- one failing payment (missing contract, bug) is reported as `ERROR` with its exception class name and does not
  stop the batch.

Configuration `payment.reconciliation.*` (`application.yml`): `enabled` (default `true`; the scheduler bean does not
exist when it is `false` or unset), `initial-delay` 30 s, `fixed-delay` 60 s, `min-age` 5 min, `max-age` 24 h,
`batch-size` 100. Migrate-only mode never runs it: that context has no component scan. Logs carry payment ids,
operation types and outcomes only, never amounts, tokens, PSP references or payloads.

### Consequences
- + No payment stays unresolved because a client gave up; a claimed follow-up no longer blocks a payment forever.
- + Safe on any number of replicas without coordination.
- + Proven by `ReconciliationServiceTest` (approved, declined, unavailable, concurrent update skipped, too recent,
  batch order; past `max-age`: found approved / declined, not found, lookup unavailable or unsupported) and by
  `PaymentApiIntegrationTest.reconciliation_completes_a_refund_whose_psp_answer_was_lost`: the sandbox PSP refunds
  but its answer is lost, the job replays the call, and the amount refunded by the PSP equals `refunded_minor` (the
  test fails with a double refund if the replay uses another PSP key).
  `reconciliation_expires_an_old_authorization_the_psp_never_processed` covers `NotFound` end to end.
- + Past `max-age`, a human is needed only for PSPs without a status lookup.
- − Every replica replays the same batch: N replicas mean up to N identical PSP calls per unresolved payment and
  run. Acceptable while unresolved payments are rare; otherwise batch with `FOR UPDATE SKIP LOCKED` or move to a
  single scheduled Job (roadmap, phase 4).
- − Payments still `Unavailable` stay first in the `updated_at` order (nothing is written): with more than
  `batch-size` of them during a long PSP outage, newer ones wait for the outage to end.
- − Key rotation: a removed crypto key makes the connector decline the replayed authorization locally
  (`invalid_consumer_payload`) without reaching the PSP, although the first attempt may have been authorized.
  Old keys must stay configured until no `INITIATED` payment uses them (same constraint as for client retries).
- − `max-age` relies on the configured PSP retention; the sandbox PSP keeps its keys forever.
- − The safety of `EXPIRED` rests on each connector's `NotFound` being a real statement of the PSP: to be checked
  for every new connector against its PSP's documentation.
- − Payments whose lookup stays `Unavailable` or `Unsupported` are looked up on every run: with more than
  `batch-size` of them, newer old ones wait (same order as the replay batch).

### Observability (2026-11-29)
`ReconciliationScheduler` records `payment_reconciliation_outcomes_total{operation, resolution}`, the run timer, a
gauge of the payments reported for manual review by the last run (they are reported on every run, a counter would
grow forever) and the epoch second of the last successful run. Alerts `PaymentReconciliationStalled`,
`PaymentReconciliationManualReview`, `PaymentReconciliationErrors` and `PaymentReconciliationExpired` in
`deploy/helm/payment-app/files/payment-alerts.rules.yml`.

## Rejected
- `SELECT ... FOR UPDATE` across the PSP call: simplest correctness, worst scalability.
- Outbox + async worker for PSP calls: right answer for capture/refund at scale, but the checkout flow needs a
  synchronous authorization answer. Back-office operations stay synchronous (claim +
  reconciliation); an outbox is planned for payment events / merchant notifications instead (roadmap, phase 5).
