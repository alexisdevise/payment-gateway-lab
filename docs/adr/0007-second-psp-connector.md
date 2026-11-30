# ADR-0007 — Second PSP connector (acquirer_b)

- Status: accepted
- Date: 2026-11-29

## Context
ADR-0001 claims "adding a PSP = one `PspConnector` implementation, nothing else changes". Until now only one PSP
existed (`SANDBOX`), and the `PspAdapterPort` was shaped by it, so the claim was untested. The batch was done offline
(no PSP documentation could be read), so the second PSP is a **fictional acquirer**, `acquirer_b`, designed to differ
from the sandbox on every axis the port has to absorb:

| | Sandbox | acquirer_b |
|---|---|---|
| Authorization | `POST /authorizations` | separate payment intent `POST /v2/payments`, `capture_mode: manual`, `merchant_reference` = our payment id |
| Follow-ups | `/authorizations/{id}/captures\|cancels\|refunds` | `/v2/payments/{pspId}/captures\|reversals\|refunds` |
| Amounts | `amount_minor` + `currency` | `{"value": <long minor units>, "currency": "EUR"}` |
| Auth | `X-Api-Key` header | HMAC-SHA256 signature over timestamp + method + raw path and query + `Idempotency-Key` + body, secret from a file |
| Final outcomes | synchronous | refunds (and sometimes captures) answered `received`: accepted, result later |
| Refusals | text `refusal_reason` | numeric `refusal_code` |
| Lookup | `GET /operations?merchant_account=&idempotency_key=` | payment search `GET /v2/payments?merchant_reference=&account=`, then `GET /v2/payments/{pspId}/operations?idempotency_key=&account=` |
| Replay of a key | first answer | current state of the resource (a settled refund comes back `succeeded`) |

## Decision
- `adapter/out/psp/acquirerb/`: `AcquirerBPspConnector` (anti-corruption layer, the only place besides
  `SandboxPspConnector` that decrypts the consumer payload), `AcquirerBHttpClient` (RestClient on the JDK
  HttpClient, no redirects, `NO_PROXY`, 64 KiB body cap, bodies never logged, signature computed in a request
  interceptor on the URI, Idempotency-Key and bytes actually sent: a key rewritten on the way would turn a replay
  into a second execution, so it is signed too), `AcquirerBProperties` (`payment.psp.acquirer-b.*`,
  `enabled: false` by default, https rule, base URL without path, `connect + read <= min-age / 4`, secret file of
  32..512 printable ASCII read as bytes, wiped once the `SecretKeySpec` is built, best effort).
- Mapping onto the port:
  - the acquirer's payment id is the `PspReference` returned at authorization; it is what `PaymentTransaction`
    already stores and what `PspCalls` already passes to every follow-up. Operation ids go to the journal, as before.
  - `received` → `Unavailable` **without** `pspFault`: the outcome is unknown, the claim stays, the circuit breaker
    is not touched, and the client retry, the reconciliation replay (same key, the acquirer returns the current
    status) or the lookup past `max-age` resolves it. Never `Approved`.
  - numeric refusal codes → a bounded set of failure codes (`card_declined`, `insufficient_funds`,
    `amount_exceeds_authorization`...), anything else `psp_refused` with a WARN carrying the numeric code only
    (bounded, not personal), so a new acquirer code is noticed and mapped.
  - 5xx / 429 / timeouts / I/O → `Unavailable(pspFault=true)`; 3xx / 4xx (a bad signature included), malformed or
    ambiguous answers → `Unavailable(pspFault=false)`, logged at WARN with the status only.
  - `lookup(contract, key)`: the port gives only the PSP key. Every key the application builds starts with our
    payment id (`AuthorizationRequest.pspIdempotencyKey`, `PspCalls.pspIdempotencyKey`), which is the payment's
    `merchant_reference`. The connector searches the payment by that reference on the stored account (a durable
    record, as ADR-0004 requires), answers the authorization key from the payment's status, and a follow-up key from
    the payment's operations. `NotFound` only on an explicit empty list (no payment → no follow-up either); a bare
    404, a `received` status or a key not starting with a payment id → `Unavailable`. Search answers are checked
    against the question: a payment whose `merchant_reference` is not ours, or an operation whose `type` is not the
    one the key names (capture → `captures`, void → `reversals`, refund → `refunds`) or whose `idempotency_key` is
    another → `Unavailable(psp_bad_response)`, never `Found` / `NotFound` (a misbehaving or compromised search must
    not resolve one payment with another one's outcome). A failure of the operations search alone (5xx, 404 on an
    account mismatch) is `Unavailable` too: the claim is never abandoned on it.
  - PSP ids are allow-listed as `[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}`: they go into URL paths, where `.` / `..` are dot
    segments.
- Routing, guards and metrics: nothing to change. `RoutingPspAdapter` dispatches on `psp_code`, and
  `ResilientPspAdapter` / `MeteredPspAdapter` are built from the deployed `PspConnector` beans, so `acquirer_b` gets
  its own circuit breaker, bulkhead and `psp="acquirer_b"` meters. A merchant is routed there by a `psp_contract`
  row; the demo contract exists only in `AcquirerBPspIntegrationTest` (no seed, no migration). With the connector
  disabled, such a contract is not routed elsewhere: `RoutingPspAdapter` throws, the API answers `500
  internal_error`, an authorization stays `INITIATED` and each reconciliation run reports it as `ERROR` (existing
  behaviour, kept: remove the contract before disabling a connector).
- Shared HTTP code is **duplicated, not extracted** (response reader with body cap, transport-error classification,
  base URL and timeout checks, secret file reader, about 80 lines). Extracting it meant reworking the reviewed sandbox
  transport in the same batch that is meant to prove nothing else changes. To be extracted when a third connector
  arrives.

## What changed outside the new package, and why
- `config/PaymentConfiguration`: two conditional beans (the composition root is where adapters are chosen).
- `application.yml`: the documented `payment.psp.acquirer-b.*` defaults.
- `HexagonalArchitectureTest`: the decrypting connectors are named one by one (a new one is a reviewed decision),
  plus a rule that only they (and the payload record) use `ConsumerPayload`.
- `domain/model/PspReference` (review round 1): the allow-list now requires a letter or digit first
  (`[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}`), and the sandbox transport's copy of it follows, so `.` / `..` can never
  reach a URL path. A tightening of an existing invariant, not a change of shape; stored references starting with
  `.`, `_`, `-` or `:` would no longer load (none in this lab: both PSPs issue `auth_` / `pay_` / `op_` ids).
- **`application/`: unchanged. `domain/`: only the `PspReference` allow-list above; no port or model change.**

## Consequences
- + ADR-0001's claim now holds on two PSPs that differ in shape, auth, asynchrony and lookup.
- + Asynchronous answers needed no new port type: "accepted, result later" is exactly the existing "outcome unknown,
  not the PSP's fault", and reconciliation already resolves it.
- − The lookup depends on the PSP key format (payment id first). This is an implicit contract between `PspCalls` and
  the connector, covered by tests on both sides, not by the type system. If a PSP ever needs more than the key, the
  port should pass the stored `PspReference` to `lookup` (a port change, not done now: not needed yet).
- − A `received` refund keeps the payment claimed until reconciliation (min-age 5 min, then a replay or a lookup):
  merchants see a 503 for an accepted refund. Inbound webhooks (roadmap Phase 1) will shorten this.
- − Duplicated transport code between the two HTTP connectors (see above).

## Next steps
- Inbound webhooks for `received` operations (HMAC, constant-time comparison, timestamp window, dedupe by event id):
  done, [ADR-0008](./0008-psp-webhooks.md).
- When deployed: its API host joins the FQDN egress list and its signing secret is mounted from Key Vault through
  ESO (ADR-0006). No Helm or Terraform change in this batch.
- Extract the shared HTTP pieces when a third connector is written.
