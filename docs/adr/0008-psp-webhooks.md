# ADR-0008 — Inbound PSP webhooks

- Status: accepted
- Date: 2026-11-30

## Context
Some PSP answers are not final: `acquirer_b` accepts refunds (and sometimes captures, or an authorization) as
`received` and decides later (ADR-0007). Until now the payment stayed claimed until the reconciliation job resolved
it (ADR-0004: `min-age` 5 min, then a replay or, past `max-age`, a status lookup): merchants saw a 503 for an
accepted refund and waited minutes for an outcome the PSP already had. PSPs push those outcomes as webhooks. A
webhook endpoint is a new, **public, unauthenticated-by-API-key** entry point that changes payment state: it must be
treated as hostile input until proven otherwise.

### Threat model of `POST /api/v1/psp/{pspCode}/webhooks`
| Threat | Defence |
|---|---|
| **Forgery** (anyone can reach the path) | HMAC-SHA256 of the raw body with a per-PSP webhook secret, verified on the bytes as received, **before** any parsing; constant-time comparison (`MessageDigest.isEqual`, no early exit, checked by an ArchUnit test). No API key is accepted there, and the webhook authentication opens no other chain. |
| **Replay** of a captured delivery | Signed timestamp, window `tolerance` (default 5 min) in **both** directions (an old delivery, or one dated in the future to outlive the window). Inside the window, replays are absorbed by the event-id de-duplication. |
| **Duplicate / concurrent redelivery** (PSPs deliver at least once) | `psp_webhook_event (psp_code, event_id) UNIQUE`, inserted in the **same transaction** as the payment update: the second delivery hits the constraint (DUPLICATE, 200), never a second application. |
| **Reordering / late events** | The event is only applied when its key is the key of what is **pending now**; anything else is compared with our records: same outcome → ignored, contradicting outcome → CONFLICT. Event timestamps are never used to order. |
| **Cross-account / cross-PSP confusion** (an event of another merchant account, or of another PSP, naming our payment id) | The payment must have `psp_code` = the PSP whose secret verified the signature (from the path, never from the body), `psp_merchant_account_ref` = the event's account, the key must be exactly the one we build for that operation (type, capture amount, refund key), amount and currency must match. |
| **DoS by large / slow bodies** | `Content-Length` over the cap (default 64 KiB) → 413 before reading; 415 for anything but `application/json`; the signature header is pre-checked (present, strict format, timestamp in the window) **before any byte of the body is read**, so an unsigned or replayed request cannot hold a thread by trickling its body; then at most cap + 1 bytes are read (chunked bodies), else 413; HMAC last. A request with a fresh, well-formed but forged header still gets its body read (up to the cap): the ingress must bound that (see Ingress). |
| **Information leak** | Unknown or disabled PSP code (or an enabled one spelled with a percent-encoding) → the same 404 `not_found` as the deny-by-default chain. An **enabled** PSP code is distinguishable (it answers 401 `PspSignature`): which PSPs have webhooks on is not treated as a secret. Every processed event (applied, ignored, conflict, duplicate) gets the same `200 {"status":"received"}`. 401 bodies do not say why (the WARN log does). |
| **Secret compromise / rotation** | Webhook secret distinct from the request-signing secret (checked at startup: one leak must not allow both calling the PSP as us and forging its outcomes). Two active secrets (current + previous) for a rotation without failed deliveries. |
| **Logging of sensitive data** | Logs carry PSP code, event id, payment id, operation, outcome and a bounded reason; never the body, the signature, the secret or the account. The table stores no payload. |

## Decision
### Endpoint and authentication
- A new `SecurityFilterChain` (order 3, before "other `/api/**` denied") matches `/api/v1/psp/{pspCode}/webhooks`.
  `PspWebhookAuthenticationFilter` (not a bean: it would otherwise also run outside the chain) does, in order:
  404 for a PSP code without an enabled `PspWebhookVerifier` (any method), or whose raw URI is not the canonical
  spelling → non-POST left unauthenticated (401) → 413 on `Content-Length` → 415 → header pre-check
  (`PspWebhookVerifier.precheck`: presence, format, timestamp window; 401 without reading the body) → body read up to
  cap + 1 (413) → HMAC (401 `unauthenticated`, `WWW-Authenticate: PspSignature ...`, WARN log with
  `missing_signature` / `invalid_signature` / `stale_timestamp`) → request authenticated as `PspWebhookAuthenticationToken` (`ROLE_PSP_WEBHOOK`, which no consumer has); the
  verified bytes are passed to the controller as a request attribute, so it parses exactly what was verified.
- Per PSP: `PspWebhookVerifier` (`adapter/in/web/webhook`). `acquirer_b`: `AcquirerBWebhookVerifier`,
  `AcquirerBWebhookProperties` (`payment.psp.acquirer-b.webhook.*`: `enabled` false, `secret-file`,
  `previous-secret-file`, `tolerance` 5 m (1 s..15 m), `max-body-size` 64 KB (1 KB..1 MB)); requires the connector
  to be enabled. Secret files follow the signing-secret rules (32..512 printable ASCII, read as bytes, wiped).
  Sandbox webhooks: not implemented (the simulated sandbox has nothing asynchronous).
- What both the inbound and the outbound `acquirer_b` adapters must agree on (PSP code, refusal codes, secret file
  rules) moved to `adapter/psp` (`SecretFiles`, `acquirerb/AcquirerBCodes`): an inbound adapter may not depend on an
  outbound one (`HexagonalArchitectureTest`).

### Canonical signed string (acquirer_b)
Header `X-AcqB-Webhook-Signature: t=<epochSeconds>,v1=<hex>[,v1=<hex>]` (`t` 1..12 digits, each `v1` 64 lowercase
hex, at most 3, no spaces, nothing else; anything else is `invalid_signature`).

```
v1 = lowercase_hex( HMAC-SHA256( webhook_secret, ASCII(t) || 0x0A || raw_body_bytes ) )
```
`t` exactly as it appears in the header. Valid when any `v1` equals the HMAC of any active secret and
`|now - t| <= tolerance`.

### Event model
The acquirer's JSON (`event_id`, `type` authorization | capture | reversal | refund, `outcome` approved | declined,
`merchant_account`, `merchant_reference` = **our PSP idempotency key**, `psp_reference` (required when approved),
`amount {value, currency}`, optional `refusal_code`, `created_at`) is mapped by the verifier to the connector-neutral
`HandlePspEventUseCase.PspEvent` (domain port in), whose constructor validates again: event id and account
allow-listed like a `PspReference`, key charset, amount > 0, ISO-4217 currency, outcome Approved / Declined only,
bounded failure code. Unknown fields are ignored, wrong types are a 400.

### Application: `PspEventService` (no PSP call)
1. event id already recorded → DUPLICATE;
2. payment id = prefix of the key (canonical UUID), else IGNORED `unknown_reference`; payment loaded without merchant
   scope through its own port `UnscopedPaymentLookupPort` (not on `PaymentRepositoryPort`, so the consumer use cases
   cannot reach it; an ArchUnit rule allows it in `PspEventService` only), else `unknown_payment`;
3. `psp_mismatch`, `account_mismatch` (stored account; the merchant contract for rows older than V3),
   `reference_mismatch` (the key is not the one we build for the event's type / amount / refund key),
   `amount_mismatch` (currency, or amount of the operation);
4. key = key of what is pending (`<id>:authorize` if INITIATED, else `PspCalls.pspIdempotencyKey(pending)`) →
   **applied through `PspOutcomes`**, the transitions `PspCalls` uses for a synchronous answer, a client retry, a
   replay and a lookup (extracted from `PspCalls`, not duplicated) → APPLIED;
5. otherwise, compared with our records: approved here and approved by the PSP (same reference for an
   authorization) → IGNORED `already_resolved`; nothing recorded and declined → IGNORED `not_pending`; approved by
   the PSP but not here (`approved_not_recorded`), or opposite outcomes (`outcome_mismatch`) → **CONFLICT**: payment
   unchanged, ERROR log, `payment_psp_webhook_events_total{outcome="conflict"}`, alert `PaymentPspWebhookConflict`.
6. `PspEventLogPort.record` inserts the event row then saves the payment (version check) in **one transaction**; a
   lost optimistic lock (client retry, reconciliation) rolls both back and the event is evaluated again on the fresh
   payment once; a second loss → 503 `concurrent_update` + `Retry-After: 5`, nothing recorded: the PSP redelivers.

Responses: 200 (applied / ignored / conflict / duplicate, same body), 400 `invalid_request` (signed but unreadable),
401, 404, 413, 415, 503 + Retry-After. All errors RFC 7807.

### Trust: apply the signed event, or fetch before trust?
**Applied as is.** The signature authenticates the PSP with a secret used for nothing else; every field that could
point the outcome at the wrong payment (PSP, account, key, operation, amount) is checked against our own records;
only the outcome of what is pending is applied, contradictions are never applied. Fetching the operation from the
PSP for every event would double the PSP load, put a PSP call (timeouts, circuit breaker) inside the webhook path and
turn a PSP slowdown into a redelivery storm; reconciliation already re-reads the PSP for whatever webhooks miss.
The residual risk is a **stolen webhook secret**: it would allow forging "approved" outcomes for operations that are
really pending. Accepted for the lab; mitigations: dedicated secret, rotation with two active secrets, conflict
alerts. Next step if a real PSP is integrated: fetch-before-trust for approvals above a threshold (no flag shipped
now: an unused flag is untested code).

### Reconciliation stays the fallback
Unchanged code and behaviour. Webhooks now resolve most asynchronous outcomes within seconds; anything they miss
(PSP without webhooks, lost or refused deliveries, ignored events) is still replayed after `min-age` or looked up
past `max-age` (ADR-0004). The race is safe both ways: optimistic locking makes the slower of the two save nothing
(`PspWebhookIntegrationTest.a_webhook_racing_the_reconciliation_replay_is_applied_once`).

### Persistence
Flyway `V4__psp_webhook_event.sql`: `id`, `psp_code`, `event_id`, `received_at`, `payment_id` (nullable FK),
`outcome` (APPLIED | IGNORED | CONFLICT), `reason` (bounded code); `UNIQUE (psp_code, event_id)`, CHECKs on outcome,
reason and event id charset. No payload, no signature, no PII.

### Ingress
The webhook path must be reachable by the PSP (public ingress route), while the consumer channels may stay private.
On the public route, when the ingress lands (none in the chart yet, roadmap phase 6):
- expose only `POST /api/v1/psp/<pspCode>/webhooks`, restricted to the PSP's published **source ranges** at the
  ingress / WAF (defence in depth: the signature stays the authority);
- **request buffering** at the ingress (the app only sees complete bodies: a slow client holds an ingress buffer,
  not a Tomcat thread), with a **short client body timeout** (a few seconds) and a **body limit** equal to the app's
  `max-body-size` (64 KB), so oversized bodies are refused before they reach the pod.

## Consequences
- + A `received` refund / capture / authorization is resolved as soon as the PSP knows, without waiting for
  `min-age`; reconciliation remains the safety net.
- + One set of transitions for every way an outcome is learned (`PspOutcomes`).
- + Contradictions between PSP and `payment_db` become visible (ERROR + alertable metric) instead of silent.
- − An event that arrives before its operation was claimed here (cannot happen with our flow: the claim is saved
  before the PSP call) would be ignored or a conflict; reconciliation then resolves it.
- − A webhook may win the race against the synchronous answer of the same call: the client then gets 409
  `concurrent_update` and its retry returns the stored result.
- − `psp_webhook_event` grows with every delivery: a purge older than the PSP redelivery window (e.g. 30 days) is
  needed before production.
- − The duplicate pre-check and the event insert are two queries; the unique constraint is the authority.

## Tests
`AcquirerBWebhookVerifierTest` (valid, previous secret, wrong secret, tampered body / timestamp, stale both ways
and edges, missing, 14 malformed headers, `MessageDigest.isEqual` used and no `Arrays.equals` / hex-string compare
(ArchUnit), parsing of every type and outcome, refusal codes, 19 malformed bodies never echoed),
`AcquirerBWebhookPropertiesTest`, `PspEventServiceTest` (every rule, every pending type, duplicates, optimistic lock
retry), `PspWebhookControllerTest` (503 + Retry-After, same 200 for every outcome, 400),
`PspWebhookAuthenticationFilterTest` (missing / malformed / stale header refused without touching the body stream),
`PspWebhookConfigurationTest` (startup refusals: connector disabled, webhook secret equal to the signing secret,
never echoing a secret),
`PspWebhookIntegrationTest` (PostgreSQL: authorization / capture / refund resolved, duplicate delivery, late and
conflicting events after reconciliation, cross-account and cross-PSP, race with the reconciliation replay, 401 / 404 /
413 (declared and chunked) / 415 / 400, logs without secret or signature), `ApiSecurityIntegrationTest` (API keys
refused on the webhook path, a valid webhook signature opens no consumer endpoint, 404 for PSPs without webhooks,
other spellings of the path (trailing slash, `/API/`, `ACQUIRER_B`, `acquirer%5Fb`, `;`, `%2F`) never reach the
handler).

## Next steps
- Helm: mount the acquirer_b signing and webhook secrets from Key Vault through ESO when the connector is deployed
  (documented in `values.yaml`, not wired: the connector is off in every environment).
- Public ingress route for the webhook path only: PSP source ranges, request buffering, short body timeout, body
  limit (roadmap phase 6). With it, `server.forward-headers-strategy: native` trusting the ingress CIDR only
  (`server.tomcat.remoteip.internal-proxies`), so the WARN logs record the PSP's address, not the ingress pod's.
- Rate-limited WARN logging of unauthenticated rejections (a flood of forged deliveries must not flood the logs;
  the counters keep the full count).
- Purge job for `psp_webhook_event` (older than the PSP redelivery window, e.g. 30 days).
- A WARN at startup and a gauge while `previous-secret-file` is set, so a finished rotation is not left half done.
- Fetch-before-trust for approved authorizations (and high-value approvals) with a real PSP.
- Strict JSON parsing (`STRICT_DUPLICATE_DETECTION`): a signed body with duplicate keys is refused instead of
  last-key-wins.
- Per-account webhook secrets if a PSP offers them (a leak then only affects one merchant account).
- Transactional outbox: notify merchants of outcomes learned from webhooks (roadmap phase 5).
