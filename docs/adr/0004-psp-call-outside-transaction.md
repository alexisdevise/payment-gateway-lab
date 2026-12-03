# ADR-0004 — No DB transaction during PSP calls, optimistic locking

- Status: accepted
- Date: 2026-11-19, revised 2026-11-28 (pending follow-up operation, then reconciliation job), 2026-11-29
  (PSP status lookup, then lookup backoff and stored PSP account)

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
  `409 concurrent_update` for the slow client. Enforced for the HTTP sandbox transport
  (`payment.psp.sandbox.mode=http`): the app refuses to start unless `connect-timeout + read-timeout` (defaults
  2 s + 10 s; `read-timeout` is the total call deadline, connect included) is at most `min-age / 4`
  (`SandboxPspProperties.requireCallTimeoutWellBelow`). Every failure of that client (timeout, connection error,
  5xx, 429, unreadable body, unexpected 3xx / 4xx, any exception of the call) is `Unavailable`, and its lookup
  answers `NotFound` only for a 404 whose body says `not_found`, on the account sent in the query.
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
- `Unavailable`: payment unchanged, asked again after `lookup-retry-backoff` (`UNAVAILABLE`);
- `Unsupported`: the PSP has no lookup endpoint, the payment is reported as `MANUAL_REVIEW` (WARN log) every
  `manual-review-backoff` until a human resolves it with the PSP back office.

A connector may answer `NotFound` only when the PSP says so from a record it keeps for good (its payment search by
merchant reference, set to the same key), never from its idempotency cache, which expires: a wrong `NotFound` on an
authorization hides money held on the customer's card. The sandbox PSP answers from its records, kept forever.
The lookup is saved with the version loaded before it, like a replay: a concurrent client retry or replica wins.
PSP states such as "received" or "pending" (known, no final outcome yet) map to `Unavailable`, never `NotFound`.

Lookup backoff (V3, `next_lookup_at`): a lookup that resolves nothing (`UNAVAILABLE`, `ERROR`: `lookup-retry-backoff`,
default 5 min; `MANUAL_REVIEW`: `manual-review-backoff`, default 1 h) sets `next_lookup_at`. Both batch queries skip
payments not due yet and order by `coalesce(next_lookup_at, updated_at), id`, so a deferred payment queues behind
those never looked at. Before, nothing was written for these outcomes: the same oldest `batch-size` payments came back
every run, newer old payments were never looked up and the PSP was asked the same question every minute. The column
is job metadata, not payment state: it is written by a plain `UPDATE` through `PaymentRepositoryPort.deferLookup`,
outside the aggregate, without a version bump or an `updated_at` change, so it never makes a client retry lose its
optimistic lock. Replays (younger than `max-age`) still write nothing when the PSP is unavailable.

Stored PSP account (V3, `psp_merchant_account_ref`): the account the authorization was sent on is stored with the
payment (`PaymentTransaction.pspMerchantAccountRef`) and `PspCalls.contractOf` builds the contract of every retry,
follow-up and lookup from it. With the merchant's current contract, a corrected or migrated `merchant_account_ref`
would make the lookup ask the wrong account: `NotFound` there would expire a real authorization or release a refund
already paid back, which the merchant could then send again. `NotFound` is only meaningful for the account the
operation was sent on. Existing rows are backfilled from `psp_contract` at migration time; rows without a matching
contract keep `NULL` and fall back to the current contract.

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
`batch-size` 100, `lookup-retry-backoff` 5 min, `manual-review-backoff` 1 h. Migrate-only mode never runs it: that context has no component scan. Logs carry payment ids,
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
- + Past `max-age`, fruitless lookups are deferred (`next_lookup_at`): they no longer starve newer payments nor ask the
  PSP the same question every run (`ReconciliationServiceTest.lookups_that_resolve_nothing_cannot_starve_the_payments_behind_them`,
  `PaymentApiIntegrationTest.a_fruitless_lookup_defers_the_payment_without_touching_its_version`).
- + Lookups and follow-ups use the stored PSP account
  (`PaymentApiIntegrationTest.a_lookup_on_the_stored_psp_account_survives_a_corrected_contract`).
- − A payment the PSP would now answer is seen at most `lookup-retry-backoff` late; a manual review is reported
  again only every `manual-review-backoff` (the `MANUAL_REVIEW` counter and the stale gauge carry the backlog).

### Observability (2026-11-29)
`ReconciliationScheduler` records `payment_reconciliation_outcomes_total{operation, resolution}`, the run timer, a
gauge of the payments reported for manual review by the last run (capped by `batch-size`, and each one is reported
only every `manual-review-backoff`: a trace of the last run, not a backlog), `payment_reconciliation_stale_payments`
(count query of every unresolved payment past `max-age`, deferred ones included: the backlog) and the epoch second
of the last successful run. Alerts in `deploy/helm/payment-app/files/payment-alerts.rules.yml`:
`PaymentReconciliationStalled`, `PaymentReconciliationMetricsAbsent`, `PaymentReconciliationManualReview` (counter),
`PaymentReconciliationBacklog` (stale gauge), `PaymentReconciliationErrors`, `PaymentReconciliationExpired`
(warning) and `PaymentReconciliationRefundExpired` (critical: a released refund can be sent twice), plus
`PaymentPspLookupNotFoundRatioHigh` (critical: a burst of `not_found` lookups points at a wrong account or mapping).

### PSP webhooks first, reconciliation as the fallback (2026-11-30)
Signed PSP webhooks ([ADR-0008](./0008-psp-webhooks.md)) now resolve most asynchronous outcomes (`received` refunds,
captures, authorizations) within seconds, through the same transitions (`PspOutcomes`, extracted from `PspCalls`).
The reconciliation job is unchanged and stays the safety net for everything webhooks miss (PSPs without webhooks,
lost or refused deliveries, ignored events). Both paths save with optimistic locking: whichever comes second saves
nothing (the job reports `CONCURRENT_UPDATE`, the webhook re-evaluates the event and finds it already resolved).

### Circuit breaker and bulkhead per PSP (2026-11-29)
`ResilientPspAdapter` (outbound adapter, hand-rolled: no Resilience4j) keeps one count-based circuit breaker and
one bulkhead (semaphore) per PSP code; the chain is `Metered(Resilient(Routing))`. It sits **before** the PSP call:
when the circuit is open (or the bulkhead full after `bulkhead-max-wait`) the PSP is not called and the answer is
`Unavailable("psp_circuit_open" | "psp_bulkhead_full")`. Nothing was sent, so this is the safest kind of unknown
outcome: the intent recorded before the call stays (INITIATED payment, claimed follow-up), the client gets
`503 psp_unavailable` (Retry-After = remaining open wait, rounded up to a 10 s bucket so clients cannot aim at the
exact half-open instant) and retries with the same Idempotency-Key, or
the reconciliation job replays it after `min-age`, with the PSP idempotency key the short-circuited call would have
carried. The PSP executes the operation at most once, whichever attempt reaches it first
(`PspCircuitBreakerIntegrationTest`).
- Failures for the breaker: only a PSP-side fault, flagged explicitly by the transport
  (`PspResponse.Unavailable#pspFault`, `PspLookup.Unavailable#pspFault`: 5xx, 429, timeout, I/O error), and
  exceptions. Never string matching on reasons. Approved / Declined and the lookup answers Found / NotFound /
  Unsupported are successes. Neutral (permit released, no half-open trial consumed): an `Unavailable` without
  `pspFault` (3xx / 4xx, unreadable answer, pending status, our client rejecting the request) and
  `Declined(invalid_consumer_payload)` (our connector, before the PSP). The one-argument constructors default to
  `pspFault=false`: an unclassified answer can never open a circuit; the cost is that a connector that forgets to
  flag its outages gets no protection, which is visible (`PaymentPspUnavailableRatioHigh` fires, the circuit never
  opens) and not dangerous.
- **Cross-tenant blast radius.** The breaker is per PSP, shared by every merchant routed to it. Before the
  classification above, one merchant (or one stolen consumer key) could open it for everyone with requests the PSP
  rejects, and the job would keep replaying those INITIATED payments first on every run, re-opening it. Now only
  PSP-side faults count, and an `Unavailable` replay is deferred like a fruitless lookup (`next_lookup_at` +
  `lookup-retry-backoff`, job metadata, no version bump), so the same rows cannot head every batch. What remains: a
  caller able to make the PSP itself time out or answer 5xx (slow requests, PSP-side rate limit per account) could
  still trip it; per-consumer rate limiting (roadmap Phase 2, "Rate limiting per consumer") caps that, and a
  per-merchant-account breaker would isolate it further (not done: more breakers, more state).
- Lookups share the breaker and the bulkhead (same PSP). An open circuit answers `PspLookup.Unavailable`, never
  `NotFound`: the job defers the payment (`lookup-retry-backoff`) and never gives an operation up because the
  circuit was open.
- Half-open: `half-open-calls` trial calls (client retries, job replays or lookups); one failure re-opens, all
  successful close. A result of a call granted before the last transition is ignored.
- Per replica: each pod opens its own circuit. Meters: `payment_psp_circuit_state{psp}` (0 closed, 1 half-open,
  2 open), `payment_psp_circuit_transitions_total{psp,from,to}`, and the outcomes `circuit_open` /
  `bulkhead_full` of `payment_psp_requests_seconds` (left out of the latency and unknown-outcome ratio queries).
  Alerts `PaymentPspCircuitOpen` (critical, 3 min) and `PaymentPspBulkheadFull` (warning).

### Rate limit per consumer (2026-12-03)

A token bucket per registered consumer on both API chains (`payment.rate-limit.*`, 429 `rate_limited` +
`Retry-After`, after authentication: a 401 / 403 consumes nothing) caps the request volume, hence the PSP cost and
load, of one consumer. It does **not** close the cross-tenant risk above: with the defaults (burst 100, 50/s) one
consumer can still fill the breaker window (20 calls, 10 minimum, 50 %) with PSP-side faults in one burst, or hold the
25 bulkhead slots with slow calls (read timeout 10 s), starving the others. Nor does it isolate consumers once the
breaker is open. The limit is per replica and in memory (effective limit N x configured; a shared store such as Redis
would make it global, later). 401 / 403 floods are not limited in the app: the ingress (phase 6) must do it per IP.

Next steps: a per-consumer concurrency cap on PSP calls below `bulkhead-max-concurrent-calls`, or a circuit breaker /
bulkhead per merchant account, is what bounds one consumer's share of the shared breaker (roadmap, phase 2).

## Rejected
- `SELECT ... FOR UPDATE` across the PSP call: simplest correctness, worst scalability.
- Outbox + async worker for PSP calls: right answer for capture/refund at scale, but the checkout flow needs a
  synchronous authorization answer. Back-office operations stay synchronous (claim +
  reconciliation); an outbox is planned for payment events / merchant notifications instead (roadmap, phase 5).
