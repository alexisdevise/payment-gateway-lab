# payment-gateway-lab

Zero-trust **Payment Proxy API** in **Java 21 / Spring Boot 4.2**, **hexagonal architecture**, PostgreSQL + Flyway,
running on **Kubernetes**: `kind` locally, AKS on Azure (Helm chart + Terraform).

> **Why this repo.** After 8 years designing payment and SaaS backends on .NET / Azure, I am getting back into
> the Java / Spring / cloud-native stack on a domain I know well: multi-PSP orchestration, idempotency, state
> machines and PII/PCI data isolation. It is a learning project built in the open: the history (small PRs, ADRs,
> [AI log](./AI.md)) is part of the deliverable.

---

## What it does

```
 checkout app ──(ECOMMERCE key)──►  POST /api/v1/checkout/payments            ┐
   own DB (PII, cart)                 psp_token + encrypted_consumer_payload   │
                                                                               │   payment-gateway-lab        ┌──► PSP A
 merchant back-office ─(MERCHANT_BO)► POST /api/v1/merchant/payments/{id}/     ├─► domain state machine ──────┤
   own DB                              capture | void | refund                 │   payment_db (no PII, no PAN)└──► PSP B
                                                                               ┘   PSP contracts & routing
```

- **Blind proxy.** Consumer apps keep their data in **their own databases**. They send the payment API only a PSP
  card token and an AES-256-GCM encrypted payload (customer, billing, order ref). `payment_db` stores the
  ciphertext as-is; it is decrypted **in memory, only inside the PSP connector**, to build the PSP request.
  → [ADR-0002](./docs/adr/0002-zero-trust-consumer-data.md)
- **No card data.** Only PSP tokens. Anything that looks like a PAN is rejected at the API boundary.
- **The payment API owns PSP contracts and routing.** Consumers never choose or talk to a PSP.
- **Two channels, isolated.** `ECOMMERCE` can only authorize/read; `MERCHANT_BO` can only capture/void/refund/read.
  The merchant scope comes from the consumer's registration (API key in `local`, OAuth2 client in AKS), never from the body
  nor from a claim; other merchants' payments answer 404.
  Enforced by Spring Security, one filter chain per channel, see [Security](#security).
- **Idempotency enforced by PostgreSQL** (`UNIQUE (merchant_id, idempotency_key)` + request fingerprint), and
  propagated to the PSP so a retry after a timeout never double-charges. → [ADR-0003](./docs/adr/0003-idempotency-strategy.md)
- **No DB transaction held during PSP calls**; optimistic locking. → [ADR-0004](./docs/adr/0004-psp-call-outside-transaction.md)
- **Signed PSP webhooks** resolve asynchronous outcomes (`received` refunds...) as soon as the PSP knows; the
  reconciliation job stays the fallback. → [ADR-0008](./docs/adr/0008-psp-webhooks.md)

### State machine (enforced in `PaymentTransaction`)

```
INITIATED ──► AUTHORIZED ──► CAPTURED ──► REFUNDED   (partial refunds keep CAPTURED)
    └──► FAILED     └──► VOIDED
```

## Code layout (hexagonal) → [ADR-0001](./docs/adr/0001-hexagonal-architecture.md)

```
com.alexis.payment
├── domain          model, ports (in/out), exceptions — zero framework imports (checked by ArchUnit)
├── application     PaymentService, ReconciliationService, PspEventService (webhooks): framework-free
├── adapter
│   ├── in/web      REST controllers per channel, RFC 7807 errors; security/: JWT bearer + API-key (`local`) AuthenticationProviders;
│   │               webhook/: signed PSP webhooks (one verifier per PSP)
│   ├── psp         what inbound and outbound PSP adapters share (secret file rules, acquirer_b codes)
│   └── out
│       ├── persistence   JPA entities + adapter (Flyway owns the schema)
│       ├── psp           RoutingPspAdapter + one connector per PSP (Sandbox: simulated or HTTP; acquirer_b: HTTP)
│       └── crypto        AES-256-GCM key ring
└── config          composition root, Spring Security filter chains (ApiSecurityConfiguration)
```

## Run it locally

Local secrets (DB password, AES payload key, SHA-256 of the consumer API keys: **profile `local` only**) live in a git-ignored `.env`.
Create it once from the template:

```bash
cp .env.example .env                                   # Windows: copy .env.example .env
```

It feeds docker compose, the kind deployment (the launch scripts turn it into the `payment-secrets` Secret) and
IDE / Maven runs of the `local` profile. The app refuses to start if a secret is missing. The values in
`.env.example` are public demo values, allowlisted for secret scanners in [`.gitleaks.toml`](./.gitleaks.toml).

**Everything in Docker** (only Docker needed):

```bash
docker compose up -d --build                           # PostgreSQL 16 + the API on :8080 (profile local)
scripts/up.sh                                          # same, then follows the app logs (Windows: scripts\launch.cmd)
```

**On Kubernetes** (Docker Desktop with its kind cluster): builds the image, imports it into every node, installs
metrics-server, creates the namespace and the Secret from `.env`, applies
[`deploy/k8s/k8s-local.yml`](./deploy/k8s/k8s-local.yml) (PostgreSQL StatefulSet, 3 to 6 app pods behind an HPA,
PDB, NetworkPolicies) and waits for the rollouts:

```bash
scripts/k8s-up.sh                                      # Windows: scripts\launchK8s.cmd; API on http://localhost:8080
```

**Or the API from your IDE / Maven** (JDK 21 + Docker):

```bash
docker compose up -d postgres                          # PostgreSQL 16 (payment_db)
./mvnw spring-boot:run -Dspring-boot.run.profiles=local
```

The image is a multi-stage build (JDK to build, JRE to run), layered jar, non-root user, heap sized from the
container memory limit, healthcheck on `/actuator/health/readiness`.

The `local` profile uses those **dev-only** keys (public on purpose, never used elsewhere) and seeds a demo PSP
contract.

```bash
KEY=order-$(date +%s)
PAYLOAD=$(java tools/EncryptPayload.java OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI= merchant-demo $KEY tools/sample-payload.json)

# ECOMMERCE: authorize
curl -s -X POST localhost:8080/api/v1/checkout/payments \
  -H "X-Api-Key: dev-ecommerce-key-local" -H "Idempotency-Key: $KEY" -H "Content-Type: application/json" \
  -d "{\"amount_minor\":4990,\"currency\":\"EUR\",\"psp_token\":\"tok_visa_4242\",\"encrypted_consumer_payload\":\"$PAYLOAD\",\"payload_key_id\":\"dev-2026-11\"}"

# MERCHANT_BO: capture then partial refund
curl -s -X POST localhost:8080/api/v1/merchant/payments/<payment_id>/capture -H "X-Api-Key: dev-merchant-bo-key-change-me"
curl -s -X POST localhost:8080/api/v1/merchant/payments/<payment_id>/refund \
  -H "X-Api-Key: dev-merchant-bo-key-change-me" -H "Idempotency-Key: refund-$KEY" -H "Content-Type: application/json" \
  -d '{"amount_minor":1000}'
```

Sandbox PSP behaviour: token `tok_sandbox_decline` → `FAILED / card_declined`; `tok_sandbox_unavailable` →
`503 + Retry-After`, payment stays `INITIATED` until retried with the same key.

**Sandbox PSP transport** (`payment.psp.sandbox.*`, `SandboxPspProperties`, validated at startup):
- `mode: simulated` (default): the PSP runs in-process, no network; the demo and most tests use it.
- `mode: http`: `HttpSandboxPspApi` (Spring `RestClient` on the JDK `HttpClient`, wire format in its javadoc).
  `base-url` must be https (plain http only for `localhost` / `127.0.0.1`). `read-timeout` (default 10 s) is the
  total deadline of one call (connect, send, headers and body: Spring 7.1 starts it when the request is sent);
  `connect-timeout` (default 2 s) is a sub-limit inside it. `connect-timeout + read-timeout` must stay at most 1/4
  of `payment.reconciliation.min-age` (ADR-0004), or the app refuses to start. No JVM proxy setting is picked up
  (an egress proxy would be explicit config). The PSP API key is read once at startup from `api-key-file` (a
  mounted Secret, config-tree style; 16..512 printable ASCII characters; a rotation needs a restart), never from an
  environment variable, and is never logged.
- Mapping: 2xx approved / refused as before; lookup 404 with `{"status":"not_found"}` → not found (a bare 404
  proves nothing); 5xx, 429, timeouts (a body stalling after the headers included), connection errors, unreadable
  bodies, a `psp_reference` outside `[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}` and other 3xx / 4xx → `Unavailable`
  (outcome unknown, same PSP key replayed later; a 4xx is logged at WARN with its HTTP status only, never a
  decline). Logs never carry a body, a header value or a URI.

**Second connector, `acquirer_b`** (`payment.psp.acquirer-b.*`, `AcquirerBProperties`, `enabled: false` by
default; [ADR-0007](./docs/adr/0007-second-psp-connector.md)): a fictional acquirer built to differ from the sandbox
(separate payment intent with manual capture, `{"value","currency"}` amounts, HMAC-SHA256 request signature from a
secret file, asynchronous `received` refunds, numeric refusal codes, lookup by merchant reference). Wire format and
signature in `AcquirerBHttpClient`'s javadoc. A merchant is routed there by a `psp_contract` row with
`psp_code = acquirer_b`. With the connector disabled, that merchant gets `500 internal_error` (authorization left
`INITIATED`, reported as `ERROR` by each reconciliation run) and is never routed to another PSP: remove or deactivate
the contract before disabling the connector.
Same transport rules as the sandbox (https, timeouts vs `min-age`, no proxy, no redirect, body cap, no body in
logs). `received` → `503` and the claim stays until the client retry or the reconciliation job resolves it;
circuit breaker, bulkhead and metrics apply per PSP automatically (`psp="acquirer_b"`). The signature covers the
`Idempotency-Key`; lookup answers about another payment, operation type or key are rejected (unavailable, never
found / not found). Application unchanged; in the domain only the `PspReference` allow-list was tightened (first
character a letter or digit).

**Resilience per PSP** (`payment.psp.resilience.*`, `PspResilienceProperties`, validated at startup;
`ResilientPspAdapter`, [ADR-0004](./docs/adr/0004-psp-call-outside-transaction.md)): one count-based circuit breaker
and one bulkhead per PSP code, per replica. Defaults: `sliding-window-size: 20`, `minimum-calls: 10`,
`failure-rate-threshold: 50` (% of PSP-side faults: 5xx, 429, timeout, I/O error, exception; declines, 3xx / 4xx,
unreadable or pending answers never count, so one merchant cannot open it for all),
`wait-in-open: 30s`, `half-open-calls: 3` (one failure re-opens, all successful close),
`bulkhead-max-concurrent-calls: 25`, `bulkhead-max-wait: 50ms`; `enabled: false` calls the PSP directly. Open
circuit or full bulkhead: the PSP is **not** called, the client gets `503 psp_unavailable` (Retry-After = remaining
open wait, rounded up to 10 s) and the payment stays `INITIATED` / claimed, to be retried with the same key or replayed by the job. Status
lookups go through the same breaker: open → unavailable (lookup deferred), never not found.

### Browser demo pages (dev only)

Two plain HTML/JS pages in [`tools/demo/`](./tools/demo) play the consumer apps: a **checkout** (`ECOMMERCE`) that
encrypts the consumer payload in the browser with WebCrypto (same format and AAD as `tools/EncryptPayload.java`) and
authorizes, and a **merchant back-office** (`MERCHANT_BO`) that captures, voids and refunds. They are in neither
the jar nor the image (`tools/` is in `.dockerignore`). Serve them with the JDK's static server, on the port the `local`
profile allows for CORS (`payment.dev-cors.allowed-origins`: `http://localhost:5500`, `http://127.0.0.1:5500`):

```bash
jwebserver -d "$(pwd)/tools/demo" -p 5500 -b 127.0.0.1     # then open http://localhost:5500
```

API URL, API keys and AES key are editable in each page's settings panel, pre-filled with the public demo values
(kept in the browser's localStorage). The API has no list endpoint, so the back-office remembers the payment ids
created from the checkout page in localStorage. Errors are shown as the raw RFC 7807 `ProblemDetail`.
CORS is only enabled by the `local` profile, with explicit origins (never `*`).

## Security

Spring Security 7, all stateless (no session, no cookie, no saved request, no form login / HTTP basic, no generated
default user), default security headers kept (`nosniff`, `X-Frame-Options: DENY`, `Cache-Control: no-store`). `config/ApiSecurityConfiguration` declares one `SecurityFilterChain` per URL space, first match wins:

| Chain | Matches | Rule |
|---|---|---|
| ECOMMERCE | `/api/v1/checkout/**` | `Authorization: Bearer` JWT with app role `payments.authorize` (profile `local`: or `X-Api-Key`) → `ROLE_ECOMMERCE` required |
| MERCHANT_BO | `/api/v1/merchant/**` | `Authorization: Bearer` JWT with app role `payments.manage` (profile `local`: or `X-Api-Key`) → `ROLE_MERCHANT_BO` required |
| PSP webhooks | `/api/v1/psp/{pspCode}/webhooks` | no API key: HMAC signature of the raw body (404 for a PSP without enabled webhooks, 413 / 415 before the signature, 401 missing / invalid / stale), `ROLE_PSP_WEBHOOK`, POST only ([ADR-0008](./docs/adr/0008-psp-webhooks.md)) |
| other API | `/api/**` | denied: 401 without valid credentials, 403 `wrong_channel` with them |
| management | actuator, **management port 8081 only** | `health`, `info`, `prometheus`, `metrics` open (kubelet probes, Prometheus; the port is not in the Service and the NetworkPolicy limits who reaches it); any other actuator path 404. The app refuses to start, and the chart to render, if that port is not distinct from the API port |
| default | everything else, both ports | 404 `not_found` (deny by default) |

**OAuth2 client credentials** ([ADR-0009](./docs/adr/0009-oauth2-client-credentials.md)): the consumers are Entra ID
app registrations that call the API with a JWT access token from the client credentials flow.
`JwtConsumerAuthenticationProvider` checks, in this order: header `alg` = RS256 (`none`, HS256 forged with the public key, RS384...
refused), signature against the issuer's keys (`jwk-set-uri`, no OIDC discovery: the application starts without
network; keys cached 1 h, refetch for an unknown `kid` rate limited to one per 30 s, last good set served for 6 h
during an outage, explicit timeouts and size limit), exact `iss`, `payment.security.jwt.audience` in `aud` (the API
registration's client id, a GUID: v2 tokens never carry `api://...`, which fails the startup), `exp` required,
`exp` / `nbf` with `clock-skew` (default 60 s), no `scp` claim and `oid` = `sub` when present (a delegated user token is
not a consumer).
The token's `azp` (v2; `appid` for a v1 token without `azp`) must be the `client-id` of a `payment.consumers` entry:
**the principal, merchant included, is that entry** (never a claim: tests send a `merchant_id` claim and it is
ignored); unknown client → 401. The `roles` claim must hold the channel's app role (`payments.authorize` for
ECOMMERCE, `payments.manage` for MERCHANT_BO), else 403 `wrong_channel` (log reason `missing_role`). Then the
`ConsumerPrincipal`, the controllers, the BOLA checks and the rate limiter are exactly those of an API key consumer.

```yaml
# Entra ID v2 (login.microsoftonline.com is in the egress list, ADR-0006); no Helm / Terraform wiring yet
payment:
  security.jwt:
    issuer: https://login.microsoftonline.com/<tenant-id>/v2.0
    audience: <payment-api-client-id>   # GUID: v2 tokens carry the client id in aud; an api:// value fails the startup
    jwk-set-uri: https://login.microsoftonline.com/<tenant-id>/discovery/v2.0/keys   # https (http: localhost only)
    clock-skew: 60s
  consumers:
    - {id: checkout-web, channel: ECOMMERCE, merchant-id: merchant-demo, client-id: <checkout app registration>}
```

**API keys exist in profile `local` only**, and `local` itself is refused together with `azure`, and inside a
Kubernetes pod unless `payment.allow-local-on-k8s=true` (set by `deploy/k8s/k8s-local.yml` for kind). There `ApiKeyAuthenticationProvider` hashes the presented `X-Api-Key`
(SHA-256) and compares it in constant time with every `api-key-sha256` of `payment.consumers`; JWT is optional there
(all of `payment.security.jwt.*`, and at least one `client-id`, or none). **Everywhere else** the API key filter is not
registered (an `X-Api-Key` header is an unauthenticated request: 401), and the application **refuses to start** if the
`payment.security.jwt.*` settings are missing, a consumer has no `client-id`, or a consumer still has an
`api-key-sha256` (fail fast rather than ignore a leftover hash). The Helm chart renders the `azure` configuration
accordingly (`consumers[].clientId`, `jwt.*`, no API key file).

The authenticated principal is a `ConsumerPrincipal` (consumer, channel, merchant) that the controllers read with
`@AuthenticationPrincipal`: the merchant never comes from the request. Errors are RFC 7807: 401 `unauthenticated` (+
`WWW-Authenticate: Bearer realm=..., error="invalid_token"` outside `local`, an `ApiKey` challenge next to it in
`local`; never the token), 403 `wrong_channel` (+ `Bearer error="insufficient_scope"` for a token), 400
`invalid_request` for URLs refused by the firewall (`;`, encoded `/`...). Each 401 / 403 is logged at WARN with
method, sanitized path, remote address and a bounded reason (`missing_api_key`, `invalid_api_key`, `wrong_channel`,
`missing_credentials`, `api_key_not_accepted`, `expired`, `wrong_issuer`, `wrong_audience`, `unsupported_alg`,
`invalid_token`, `unknown_client`, `missing_role`...), never the key nor the token nor a claim (the client id of a
signature-verified token with an unknown client is the only exception). Browser preflights (profile `local` only) are
answered by the dev CORS filter, which runs before the chains.

**Rate limit per consumer** (`adapter.in.web.ratelimit`, `payment.rate-limit.*`): a hand-rolled token bucket per
registered consumer id (`payment.consumers`: the map is built at startup, never keyed by anything the caller sends),
lazy refill, no background thread. It runs in both consumer chains **after** authentication and authorization: a 401
(no / unknown key) or a 403 (`wrong_channel`) consumes no token, so flooding with bad keys cannot starve a real
consumer. Over the limit: `429` `rate_limited` ProblemDetail (`urn:payment-gateway:problem:rate_limited`) +
`Retry-After` (whole seconds, always 1 with the 1 token per second minimum refill); the controller is not called and nothing is written to the
database. WARN log: channel, consumer id, reason (never a key), throttled per consumer: the first refusal, then at most
one line per 10 s with the number of suppressed ones. Defaults 100 requests burst, 50 per second per consumer,
overridable per channel (`channels.merchant-bo.capacity` / `refill-per-second`), validated at startup. The PSP
webhooks and the management port are **not** limited. The limit is **per replica** (in memory): with N replicas a
consumer may send up to N x `capacity` at once, and N x `refill-per-second` sustained; a shared store (Redis) would give a
global limit and is a later option. **What it does not do:** it caps the request volume (and so the PSP cost and load)
of one consumer, it does **not** protect the shared PSP circuit breaker or bulkhead. With the defaults (burst 100,
50/s) one consumer can still fill the breaker window (20 calls, 10 minimum) with PSP-side faults in one burst, or hold
the 25 bulkhead slots with slow calls (read timeout 10 s) and starve the others
([ADR-0004](./docs/adr/0004-psp-call-outside-transaction.md), cross-tenant blast radius). Backlog: a per-consumer
concurrency cap on PSP calls below `bulkhead-max-concurrent-calls`, or a breaker / bulkhead per merchant account.
Also, 401 / 403 floods are **not** limited by the app (they cost a SHA-256 and a log line, and must not consume a real
consumer's tokens): a per-IP / global limit at the ingress (roadmap phase 6) is the required control for them.

Behind the ingress (not deployed yet, roadmap phase 6), TLS ends at the ingress and the app sees plain HTTP:
- **HSTS is set at the ingress**, not by the app. Spring Security only writes `Strict-Transport-Security` on requests
  it sees as secure, so the app sends none today.
- **Remote address**: the WARN logs record `request.getRemoteAddr()`, which is the ingress pod, not the client, until
  prod sets `server.forward-headers-strategy: native` with `server.tomcat.remoteip.internal-proxies` limited to the
  ingress CIDR (PCI DSS 10.2.2: origination of the event). Not enabled now: without that CIDR, any caller could
  forge `X-Forwarded-For` and write the address of its choice in the audit log. Tracked in ADR-0006, next steps.

## Tests

```bash
./mvnw test                                   # everything (integration tests need Docker)
./mvnw test -Dtest=PaymentTransactionTest     # targeted
```

| Test | What it proves |
|---|---|
| `PaymentTransactionTest` | state machine, amounts, partial capture/refund, one pending follow-up at a time, reconciliation expiry, PAN guard |
| `AesGcmPayloadCipherTest` | round trip, fresh IV, tamper detection, AAD binding, key rotation |
| `PaymentServiceTest` | idempotent replay, key reuse conflict, PSP timeout + resumed retry, concurrent follow-up refused before the PSP, lost insert race, optimistic lock |
| `ReconciliationServiceTest` | reconciliation job: approved / declined / still unavailable (deferred, so poisoned payments cannot head every batch), concurrent update skipped, too recent ignored, batch order; too old: PSP status lookup (found, not found → expired, unavailable, unsupported → manual review), fruitless lookups deferred so they cannot starve newer payments, lookups and follow-ups on the PSP account stored with the payment |
| `MeteredPspAdapterTest`, `ReconciliationSchedulerTest` | metric names as Prometheus scrapes them, tags (no payment id, no PSP reason), amounts counted only when approved, manual-review gauge of the last run, stale backlog gauge, failed run logged by exception class only |
| `HttpSandboxPspApiTest`, `SandboxPspPropertiesTest` | HTTP transport against a JDK `HttpServer` stub: approved / refused for the four operations, `Idempotency-Key` and API key headers, shopper data only in the authorization body, lookup found / scoped not found / bare 404 and 5xx → unavailable, 5xx / 429 / timeouts / connection refused → `Unavailable` flagged `pspFault` (counted by the circuit breaker), 4xx / redirects / malformed or pending body / client-side error → `Unavailable` without it, read timeout after the PSP processed the call then replay with the same key → memoized answer (refunded once), logs without body, PII or API key; startup validation (https, timeouts vs `min-age`, key file) |
| `AcquirerBPspConnectorTest`, `AcquirerBPropertiesTest` | second connector against its own JDK `HttpServer` stub (`AcquirerBHttpStub`, verifies every HMAC signature in constant time, memoizes by account + key, keeps payments and operations searchable): approved / refused for the four operations, numeric refusal codes mapped to bounded codes, `received` refund / capture → `Unavailable` without `pspFault` then the replay gets the settled result (refunded once), lookup by merchant reference (found / declined / received / scoped not found / bare 404 / ambiguous) and of follow-ups by idempotency key, signature recomputed from the recorded request (`Idempotency-Key` line included), a signed request replayed with a rewritten key → 401, wrong secret or stale timestamp → 401 → `Unavailable`, search answers about another payment / operation type / key and a failing operations search → `Unavailable`, never found / not found, dot-segment PSP ids rejected, unmapped refusal codes logged by number only, 5xx / 429 / timeouts / connection refused flagged `pspFault`, 4xx / redirects / malformed not, PII only in the authorization body, logs without body, PII, secret or PSP ids; startup validation (base URL without path, secret bytes) |
| `AcquirerBPspIntegrationTest` | real PostgreSQL, a merchant routed to `acquirer_b` by its contract: authorize → capture → refund through the REST API, PSP payment id stored as `psp_reference`, `psp="acquirer_b"` breaker gauge and meters; a refund answered `received` (503, claim kept) settled later and resolved by the reconciliation lookup to APPROVED, lookups only, refunded once; an operations search failing alone (503, 404) leaves the refund claim in place until it answers |
| `CircuitBreakerTest`, `BulkheadTest`, `ResilientPspAdapterTest`, `PspResiliencePropertiesTest`, `ProblemDetailsHandlerTest` | breaker state machine with a mutable clock (minimum calls, threshold over a sliding window, open wait, half-open success / failure, trial slots under 16 concurrent callers, late results of an earlier state ignored); bulkhead full / max wait / interrupt; decorator: open → PSP not called and `Unavailable("psp_circuit_open")`, declines, invalid payloads and 3xx / 4xx / pending answers (no `pspFault`) never open it nor use a half-open trial, 5xx / timeouts and exceptions (sneaky checked ones included) do, one breaker per PSP, lookups share it and never answer not found when open, full bulkhead → `psp_bulkhead_full` without opening, slots released on exception and handed back in half-open; meters as Prometheus scrapes them; transition counters from startup; Retry-After from the open wait in 10 s buckets |
| `PspCircuitBreakerIntegrationTest` | real PostgreSQL + `mode=http`: 8 rejected requests (4xx) leave the circuit closed, then the stub answers 5xx until the circuit opens, then nothing reaches it (503 + Retry-After, payment `INITIATED`), after the wait a client retry closes it, and the reconciliation job authorizes the payment rejected while open with `<id>:authorize`, sent exactly once |
| `HexagonalArchitectureTest` | CLAUDE.md rules as code (ArchUnit), only `SandboxPspConnector` and `AcquirerBPspConnector` decrypt among the PSP adapters or use the plaintext `ConsumerPayload`, only `adapter.in.web` and `config` use Spring Security |
| `TokenBucketTest`, `RateLimitPropertiesTest`, `RateLimitIntegrationTest` | token bucket with a mutable time source (burst, lazy refill capped at the capacity, no rounding loss on partial refills, `Retry-After` always 1 second, log throttle (first refusal, then once per 10 s with the suppressed count), time going backwards, extreme values without overflow, 64 threads never granted more than the capacity); properties validation at startup (empty channel entry: clear error) and kebab-case channel override binding, one bucket per consumer id; real PostgreSQL: 429 ProblemDetail + `Retry-After` on both chains after the burst, no payment row for a rejected request, another consumer unaffected, 401 / 403 consume no token, signed webhooks beyond the capacity and the management port not limited, WARN log without key, meter without consumer label |
| `ApiSecurityDefaultProfileTest` | without profile `local`: HEAD / OPTIONS / GET / POST without token → 401 (`Bearer` challenge only) on both channels, no `Access-Control-Allow-Origin` on a preflight nor a 401, no CORS filter in any of the 6 chains |
| `AcquirerBWebhookVerifierTest`, `AcquirerBWebhookPropertiesTest`, `PspEventServiceTest`, `PspWebhookControllerTest`, `PspWebhookAuthenticationFilterTest`, `PspWebhookConfigurationTest` | webhook signature (current / previous secret, wrong secret, tampered body or timestamp, stale both ways, missing, malformed headers, constant-time comparison checked with ArchUnit), strict event parsing never echoing values; use case: every pending type applied, duplicates, unknown reference / payment, PSP / account / key / amount mismatches ignored, late events ignored, contradictions → CONFLICT without change, one retry on a lost optimistic lock then 503 + Retry-After; a missing / malformed / stale signature header refused before the body is read; startup refused when the connector is off or a webhook secret equals the signing secret |
| `PspWebhookIntegrationTest` | real PostgreSQL + acquirer_b stub: `received` authorization / capture / refund resolved by a signed webhook, redelivery processed once, late event after reconciliation ignored and a contradicting one counted as conflict, cross-account / cross-PSP events ignored, webhook racing the reconciliation replay applied once, 401 / 404 / 413 (declared and chunked) / 415 / 400, logs without secret or signature |
| `JwtPropertiesTest`, `ConsumerClientRegistryTest`, `ConsumerJwtValidatorTest`, `ApiSecurityProblemHandlerTest` | `payment.security.jwt.*` (all or nothing, https except localhost, skew 0..5 min); client-id → consumer mapping (unique, exact, hashes refused and a client-id required outside `local`); claims (exact issuer, `aud` contains, `exp` required, skew on `exp` / `nbf` at the boundary, `scp` refused, bounded error codes); 401 challenges per accepted method |
| `JwtConsumerAuthenticationProviderTest` | real RSA signatures against a JWKS served by a JDK `HttpServer` (`LocalJwtIssuer`): valid token → configured consumer + channel authority; merchant claims ignored; `azp` over `appid`; unknown client; app role missing / of the other channel / wrong shape → no authority; `none`, HS256 with the public key, RS384, foreign key, unknown key id, tampered payload, garbage refused; reasons without token or claim in the exception; unreachable key set refused and logged once (cause class only); 50 tokens with random key ids = at most one key set fetch; keys endpoint down after the cache TTL: valid tokens still accepted; `oid` ≠ `sub` refused; building the decoder makes no call |
| `OAuth2ClientCredentialsIntegrationTest` | real PostgreSQL, no `local` profile: every endpoint × no token / expired / wrong issuer / wrong audience / `alg: none` / HS256 forged with the public key / foreign key / unknown client / delegated user token (`scp`) / missing role / other channel's role / other channel / other merchant / owner → 401 (`Bearer error="invalid_token"`) / 403 `wrong_channel` (`insufficient_scope`) / 404 / 2xx, refused calls change nothing; `X-Api-Key` refused outside `local` (no provider bean, no API key filter, no default user), ignored next to a valid token; merchant claim ignored; skew 60 s; header only (query parameter, other scheme, two tokens); key set fetched once; WARN logs with reasons and never a token segment or claim |
| `LocalProfileGuardTest` | `local` + `azure` refused; `local` with `KUBERNETES_SERVICE_HOST` refused unless `payment.allow-local-on-k8s=true`; usual setups start |
| `OAuth2RateLimitIntegrationTest` | 429 + `Retry-After` for a token consumer over its bucket, 401 / 403 spend no token, another consumer unaffected |
| `ConsumerAuthenticationStartupTest` | outside `local`: JWT settings required, API key hash or missing client-id → startup failure (also through a real `SpringApplication`); in `local` API keys alone or with JWT (an entry with a client-id and no hash is JWT only), JWT and client ids go together |
| `AzureProfileStartupTest` | profile `azure` as the chart renders it: config tree + consumers file bound; the WEB application refuses to start without the JWT settings and starts with a client-id and complete JWT settings (no API key provider) |
| `ManagementPortStartupTest` | the app refuses to start when the actuator is not on its own port (unset, same as `server.port`, 8080 by default, disabled); accepts a separate or random port |
| `ApiKeyAuthenticationProviderTest` | registered key → its consumer and only its channel role, no credential kept; unknown / empty / padded key → bad credentials without the key in the message; a presented key never in `toString` and cannot be flipped to authenticated; startup fails on no consumer, a hash shared by two entries (one id may hold two keys for a rotation), a hash that is not 32 bytes of hex, a missing id / channel / merchant, never with the hash in the message |
| `ApiSecurityIntegrationTest` | real PostgreSQL: every endpoint (authorize, checkout GET, capture, void, refund, merchant GET) × no key / invalid key / other channel / other merchant / owner → 401 + `WWW-Authenticate` / 401 / 403 `wrong_channel` / 404 `payment_not_found` (authorize: a new payment, never another merchant's replay) / 2xx, refused calls change nothing; `/api/**` outside both channels refused; webhook path: no API key accepted, a valid webhook signature opens no consumer endpoint, 404 for PSPs without webhooks; anything else 404; `/error` and upper-case `/API/...` → 404; `;`, `%2F`, `%2e%2e`, `%5C`, `//` → 400 (firewall ProblemDetail, or Tomcat); an error dispatch behind an API chain keeps its status (500, not 404); 404s tagged `uri="NOT_FOUND"`; open actuator endpoints without key on the management port only, other actuator paths 404; no generated password, no `UserDetailsService`, no `Set-Cookie`, security headers present; WARN logs with reason, never the key; local CORS preflight and CORS headers on a 401 |
| `MigrateOnlyApplicationTest`, `AzureEntraAuthenticationTest` | migrate-only mode used by the Helm migration Job; passwordless (Entra token) login to PostgreSQL |
| `PaymentApiIntegrationTest` | real PostgreSQL (Testcontainers): lifecycle, 8 concurrent same-key requests → 1 row, 8 concurrent refunds never refund more than recorded, lost PSP answers resolved by the reconciliation job, old never-processed authorization expired, lookup on the stored PSP account after a contract correction, lookup deferral without version bump, rejected API keys logged without the key (`uri="UNKNOWN"` metric), actuator only on the management port, channel isolation, **raw DB row contains no customer data** |
| `HttpSandboxPspIntegrationTest` | real PostgreSQL + `mode=http` against the stub: authorize → capture → refund through the REST API, PSP keys `<id>:authorize`, `<id>:capture:<amount>`, `<id>:refund:<key>`, no in-process PSP bean left |

## Observability

`/actuator/prometheus` on the management port 8081 (`management.server.port`, never the API port 8080). Business metrics are recorded in the adapters, so the domain
and the application stay free of Micrometer. Labels are bounded sets only: never a payment id, a merchant, a PSP
reference or a PSP reason code.

| Metric (Prometheus) | Labels | Recorded by |
|---|---|---|
| `payment_psp_requests_seconds` (histogram) | `psp`, `operation` (authorize, capture, void, refund, lookup), `outcome` (approved, declined, invalid_payload, unavailable, circuit_open, bulkhead_full, error; lookup: found, not_found, unavailable, circuit_open, bulkhead_full, unsupported) | `MeteredPspAdapter`, outer decorator of the PSP port (`circuit_open` / `bulkhead_full`: not sent to the PSP, near-zero time, left out of latency queries) |
| `payment_psp_circuit_state` (gauge) | `psp` | `ResilientPspAdapter`: 0 closed, 1 half-open, 2 open (per replica) |
| `payment_psp_circuit_transitions_total` | `psp`, `from`, `to` (closed, half_open, open) | `ResilientPspAdapter` |
| `payment_psp_approved_amount_minor_total` | `psp`, `operation`, `currency` | `MeteredPspAdapter` (approvals seen, replays included: `payment_operation` stays the accounting record) |
| `payment_reconciliation_runs_seconds` | `result` (success, error) | `ReconciliationScheduler` |
| `payment_reconciliation_outcomes_total` | `operation`, `resolution` | `ReconciliationScheduler` |
| `payment_reconciliation_manual_review_payments` (gauge, last run only: capped by the batch size, each payment reported once per `manual-review-backoff`) | | `ReconciliationScheduler` |
| `payment_reconciliation_stale_payments` (gauge, backlog) | | `ReconciliationScheduler` (count of every unresolved payment past `max-age`, deferred ones included) |
| `payment_reconciliation_last_success_seconds` (gauge, epoch s) | | `ReconciliationScheduler` |
| `payment_api_rate_limit_requests_total` | `channel` (ecommerce, merchant_bo), `outcome` (allowed, limited) | `RateLimitFilter` (authenticated consumer requests; `limited` = 429, per replica; no consumer label) |
| `payment_psp_webhook_events_total` | `psp`, `outcome` (applied, ignored, duplicate, conflict, malformed, retry_later) | `PspWebhookMetrics` (webhook controller) |
| `payment_psp_webhook_rejections_total` | `psp`, `reason` (missing_signature, invalid_signature, stale_timestamp, too_large, unsupported_media_type) | `PspWebhookMetrics` (webhook filter; unknown PSP codes not counted) |
| `http_server_requests_seconds` (histogram) | Spring MVC defaults (401 / 403 rejected by the security chains: `uri="UNKNOWN"`; deny-by-default 404: `uri="NOT_FOUND"`) | Spring Boot |

Alert rules: [`files/payment-alerts.rules.yml`](./deploy/helm/payment-app/files/payment-alerts.rules.yml) (metrics
absent / scrape failing, reconciliation gauge absent, PSP unknown-outcome ratio, PSP circuit open, PSP bulkhead
full, PSP p95, undecryptable payloads,
decline ratio, lookup not-found ratio, job stalled, manual review, stale backlog, job errors, expired operations
(refunds critical), webhook conflicts (critical), webhook signature failures, unprocessable webhooks, API 5xx,
401 / 403 bursts, 429 rate limiting). Dashboard: [`files/payment-dashboard.json`](./deploy/helm/payment-app/files/payment-dashboard.json).
Both are deployed by the chart as a `PrometheusRule` and a Grafana sidecar ConfigMap, with a `PodMonitor`
(`monitoring.*`, off by default: they need the Prometheus Operator CRDs).

## Roadmap

Java / application batches are done and reviewed in the main session. Infra and delivery batches (Terraform, Helm,
CI, cluster), marked 🔁, go through the [ADR-0005](./docs/adr/0005-multi-agent-review-loop.md) loop. One line = one
small batch, in order. Revised 2026-11-29: Java first, each item lists what it needs.

### Done
- [x] Hexagonal domain + ArchUnit, state machine in `PaymentTransaction`, AES-256-GCM payload bound to merchant +
  idempotency key, PSP routing port + sandbox connector
- [x] PostgreSQL / Flyway, DB-enforced idempotency + request fingerprint, operation journal, money invariants as
  `CHECK` constraints
- [x] PSP call outside the transaction: pending-operation claim, optimistic locking
  ([ADR-0004](./docs/adr/0004-psp-call-outside-transaction.md))
- [x] Reconciliation job (replay with the same PSP idempotency key) + PSP status lookup past `max-age` (expire,
  manual review only for PSPs without lookup)
- [x] Channel isolation, merchant scope taken from the credential (other merchant → 404), with Spring Security
  (one filter chain per channel, see [Security](#security))
- [x] Observability: Micrometer business metrics, Prometheus alert rules, Grafana dashboard, ECS JSON logs, see
  [Observability](#observability)
- [x] Tests: unit, ArchUnit, Testcontainers integration (concurrency, lost PSP answers, no plaintext in DB)
- [x] Docker, kind manifests, Helm chart, Terraform for Azure (AKS, PostgreSQL, Key Vault, ACR, FQDN egress,
  [ADR-0006](./docs/adr/0006-azure-target-infrastructure.md)), Spring Boot 4.2
- [x] Passwordless Postgres for the app (Entra ID), ESO admission policy, AKS RBAC limited to two principals
- [x] CI: Maven verify, Helm checks, Terraform fmt / validate / test / plan / apply (OIDC), gitleaks history scan

### Phase 0 — Housekeeping
- [ ] LICENSE + threat model `docs/threat-model.md` (data flows, trust boundaries, STRIDE per boundary, links to
  ADRs). Why: orders the items below by risk.

### Phase 1 — Real PSP integration (Java)
- [x] HTTP transport for the sandbox PSP: `RestClient`, explicit connect / read timeouts, error → `Unavailable`,
  contract tests against a JDK `HttpServer` stub (WireMock not used: no new dependency). Default mode stays
  `simulated`; no Helm / Terraform change yet (the stub host joins the dev egress list when deployed, ADR-0006).
- [x] Resilience per PSP: count-based circuit breaker (open → `Unavailable` → 503 + Retry-After, never a decline,
  nothing sent) + semaphore bulkhead per PSP code, hand-rolled (no new dependency), state gauge, transitions,
  `circuit_open` / `bulkhead_full` outcomes, alerts and dashboard panels (ADR-0004).
- [x] Second connector `acquirer_b`, a fictional acquirer (offline batch: no public docs read) built to differ
  from the sandbox: payment intent with manual capture, `Idempotency-Key` + `merchant_reference`, HMAC request
  signature, asynchronous `received` refunds → `Unavailable` (no fault), numeric refusal codes, lookup by merchant
  reference from durable records. Application unchanged, domain only a tighter `PspReference` allow-list
  ([ADR-0007](./docs/adr/0007-second-psp-connector.md)); no Helm / Terraform change yet (ADR-0006).
- [x] Inbound PSP webhooks (`acquirer_b`): own `SecurityFilterChain`, HMAC-SHA256 of the raw body (constant-time,
  current + previous secret, distinct from the signing secret), timestamp window both ways, 64 KiB cap, dedupe by
  event id in the same transaction as the payment update (Flyway V4), applied through the `PspCalls` transitions
  only when they match what is pending (PSP, account, key, amount), contradictions → conflict metric + alert;
  reconciliation becomes the fallback ([ADR-0008](./docs/adr/0008-psp-webhooks.md)). Secrets not wired in Helm yet
  (connector off in every environment).

### Phase 2 — Channel security (Java)
- [x] Spring Security: API keys as an `AuthenticationProvider`, one `SecurityFilterChain` per channel, same
  ProblemDetails; BOLA test parameterized over every endpoint and both channels (`ApiSecurityIntegrationTest`).
- [x] OAuth2 client credentials (JWT resource server): Entra ID app roles `payments.authorize` / `payments.manage`,
  consumer (and merchant) from the token's `azp` through the `client-id` of its configuration entry (not from a free
  claim, [ADR-0009](./docs/adr/0009-oauth2-client-credentials.md)), local issuer in tests, API keys only in profile
  `local` (the startup fails outside it if hashes are configured). Replaces the mTLS option (ingress / mesh). The Helm
  chart renders `consumers[].clientId` and `jwt.*` (placeholders in `values-azure-*.yaml`). 🔁 Still to do,
  infrastructure: Terraform for the Entra ID app registrations (API + one per consumer, app roles, assignment required,
  federated credentials), and deleting the `API-KEY-SHA256-*` Key Vault secrets.
- [x] Rate limiting per consumer: hand-rolled token bucket per registered consumer, after authentication on both
  consumer chains, 429 `rate_limited` + `Retry-After` ProblemDetail, metric + alert + dashboard panel. Per replica
  (in memory): N replicas allow up to N x the limit; a shared store (Redis) is a later option. It caps request volume
  per consumer, not breaker tripping or bulkhead monopolisation (ADR-0004).
- [ ] Per-consumer concurrency cap on PSP calls (below `bulkhead-max-concurrent-calls`), or breaker / bulkhead per
  merchant account: what actually bounds a consumer's share of the shared PSP breaker and bulkhead (ADR-0004).

### Phase 3 — Domain and test depth (Java)
- [ ] Property-based tests (jqwik) on `PaymentTransaction`: any sequence keeps `refunded ≤ captured ≤ amount` and
  legal transitions only.
- [ ] Mutation testing (PIT) on `domain` + `application`, threshold enforced in CI.
- [ ] Capture rules ADR + code: partial capture releases the remainder, authorization expiry (auto-void or expire
  through the reconciliation job).
- [ ] OpenAPI contract, test that every response (ProblemDetail included) matches it.

### Phase 4 — Data at scale (Java + SQL)
- [ ] Merchant list endpoint `GET /merchant/payments` (status, date range, keyset pagination); the demo back-office
  drops localStorage.
- [ ] SQL performance: 1M+ rows generator, reporting queries, indexes with `EXPLAIN (ANALYZE, BUFFERS)` before /
  after recorded in an ADR. Needs: list endpoint.
- [ ] Reconciliation batch with `FOR UPDATE SKIP LOCKED` (ends N replicas × the same PSP call, ADR-0004).
- [ ] Load test (Gatling or k6) with PSP latency injected: prove that the pool is sized by DB work, not PSP latency
  (ADR-0004). Needs: HTTP transport, resilience.

### Phase 5 — Consumer data lifecycle (Java, then 🔁 for Key Vault)
- [ ] Retention: purge `encrypted_payload` of terminal payments after N days (scheduled job, metric). No KMS yet.
- [ ] Transactional outbox: payment events (also from webhooks and reconciliation) → signed merchant notifications,
  at-least-once, retry with backoff. Needs: webhooks.
- [ ] Envelope encryption: per-payment DEK wrapped by a KEK behind a `KeyWrapPort` (local KEK, Azure Key Vault
  `unwrapKey` adapter), consumers encrypt to the API public key; crypto-shred = delete the wrapped DEK. Revises
  ADR-0002 and ADR-0006 (app identity gets unwrap-only on one key). 🔁 for the Terraform / Helm part.

### Phase 6 — Delivery and supply chain 🔁
- [ ] CI image build: SBOM (CycloneDX), vulnerability scan, push by digest, signing + provenance attestation.
- [ ] Ingress for the API (AKS application routing or Application Gateway for Containers, TLS, WAF): needed by the
  channels and the PSP webhooks.
- [ ] GitOps with Argo CD on kind (chart from the repo, image by digest), then signature verification at admission.
- [ ] Deploy to AKS dev from CI (only if the Azure spend is accepted: ADR-0006 is validated offline, never applied).

### Phase 7 — Platform hardening 🔁 (needs a real tenant / cluster)
- [ ] Migrator on Entra ID, then `password_auth_enabled = false` (makes a separate migrator vault unnecessary).
- [ ] DR: geo-redundant Postgres backup in prod, restore drill with RPO / RTO.
- [ ] Azure Firewall in prod (PCI-DSS 1.3 / 1.4), Tenant Restrictions v2, PIM on the admin group, cluster-side prod
  guards.
- [ ] Chores: `parent_id` → `user_assigned_identity_id`, `postgres-ca` ConfigMap, DNS smoke test.

## How it is built: multi-agent review loop → [ADR-0005](./docs/adr/0005-multi-agent-review-loop.md)

The infrastructure and delivery layers (Terraform, Helm, CI) are written with Claude Code, but never checked by the
agent that wrote them. Each batch goes through a loop of three subagents, defined in [`.claude/agents/`](./.claude/agents/):

| Agent | Access | Looks for |
|---|---|---|
| [`worker`](./.claude/agents/worker.md) | read / write | Implements the batch, runs `fmt`, `validate`, `terraform test`, `helm lint`. Keeps its context across rounds. |
| [`reviewer`](./.claude/agents/reviewer.md) | read-only | What would actually break: `plan` / `apply`, `helm install` / `upgrade`, a CI run; tests that do not assert what they claim; name mismatches across layers. |
| [`security-architect`](./.claude/agents/security-architect.md) | read-only | Secrets exposure, least privilege (Key Vault, AKS RBAC, OIDC), network exposure and egress, pod hardening, CI supply chain, PCI-DSS gaps. |

1. The worker delivers the batch.
2. Reviewer and security architect review it **in parallel**, starting fresh each round, and rate each finding
   blocking, important or minor.
3. The main session (orchestrator) merges the reports and rejects false positives; the worker fixes blocking and
   important findings.
4. Exit after a round with no blocking finding, or after **3 rounds**: whatever is still blocking goes to the human.

No agent commits, pushes or installs tools. The orchestrator re-runs the checks and reads the diff, and the human
reviews and commits. The reviewers are the same model family as the worker: this complements human review, it does
not replace it.

## Engineering log

- [`CLAUDE.md`](./CLAUDE.md) — rules given to the AI agent.
- [`.claude/agents/`](./.claude/agents/) — the worker / reviewer / security architect subagents (ADR-0005).
- [`AI.md`](./AI.md) — what was delegated to AI, what was wrong, how it was verified.
- [`docs/adr/`](./docs/adr) — architecture decisions and the alternatives rejected.
