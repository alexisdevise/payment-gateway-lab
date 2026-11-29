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
  The merchant scope comes from the API key, never from the body; other merchants' payments answer 404.
- **Idempotency enforced by PostgreSQL** (`UNIQUE (merchant_id, idempotency_key)` + request fingerprint), and
  propagated to the PSP so a retry after a timeout never double-charges. → [ADR-0003](./docs/adr/0003-idempotency-strategy.md)
- **No DB transaction held during PSP calls**; optimistic locking. → [ADR-0004](./docs/adr/0004-psp-call-outside-transaction.md)

### State machine (enforced in `PaymentTransaction`)

```
INITIATED ──► AUTHORIZED ──► CAPTURED ──► REFUNDED   (partial refunds keep CAPTURED)
    └──► FAILED     └──► VOIDED
```

## Code layout (hexagonal) → [ADR-0001](./docs/adr/0001-hexagonal-architecture.md)

```
com.alexis.payment
├── domain          model, ports (in/out), exceptions — zero framework imports (checked by ArchUnit)
├── application     PaymentService: use-case orchestration, framework-free
├── adapter
│   ├── in/web      REST controllers per channel, API-key filter, RFC 7807 errors
│   └── out
│       ├── persistence   JPA entities + adapter (Flyway owns the schema)
│       ├── psp           RoutingPspAdapter + one connector per PSP (Sandbox simulated)
│       └── crypto        AES-256-GCM key ring
└── config          composition root
```

## Run it locally

Local secrets (DB password, AES payload key, SHA-256 of the consumer API keys) live in a git-ignored `.env`.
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
| `ReconciliationServiceTest` | reconciliation job: approved / declined / still unavailable, concurrent update skipped, too recent ignored, batch order; too old: PSP status lookup (found, not found → expired, unavailable, unsupported → manual review) |
| `MeteredPspAdapterTest`, `ReconciliationSchedulerTest` | metric names as Prometheus scrapes them, tags (no payment id, no PSP reason), amounts counted only when approved, manual-review gauge of the last run |
| `HexagonalArchitectureTest` | CLAUDE.md rules as code (ArchUnit) |
| `MigrateOnlyApplicationTest`, `AzureEntraAuthenticationTest` | migrate-only mode used by the Helm migration Job; passwordless (Entra token) login to PostgreSQL |
| `PaymentApiIntegrationTest` | real PostgreSQL (Testcontainers): lifecycle, 8 concurrent same-key requests → 1 row, 8 concurrent refunds never refund more than recorded, lost PSP answers resolved by the reconciliation job, old never-processed authorization expired, channel isolation, **raw DB row contains no customer data** |

## Observability

`/actuator/prometheus` (port 8081 in the Helm chart). Business metrics are recorded in the adapters, so the domain
and the application stay free of Micrometer. Labels are bounded sets only: never a payment id, a merchant, a PSP
reference or a PSP reason code.

| Metric (Prometheus) | Labels | Recorded by |
|---|---|---|
| `payment_psp_requests_seconds` (histogram) | `psp`, `operation` (authorize, capture, void, refund, lookup), `outcome` (approved, declined, invalid_payload, unavailable, error; lookup: found, not_found, unavailable, unsupported) | `MeteredPspAdapter`, decorator of the PSP port |
| `payment_psp_approved_amount_minor_total` | `psp`, `operation`, `currency` | `MeteredPspAdapter` (approvals seen, replays included: `payment_operation` stays the accounting record) |
| `payment_reconciliation_runs_seconds` | `result` (success, error) | `ReconciliationScheduler` |
| `payment_reconciliation_outcomes_total` | `operation`, `resolution` | `ReconciliationScheduler` |
| `payment_reconciliation_manual_review_payments` (gauge, last run) | | `ReconciliationScheduler` |
| `payment_reconciliation_last_success_seconds` (gauge, epoch s) | | `ReconciliationScheduler` |
| `http_server_requests_seconds` (histogram) | Spring MVC defaults | Spring Boot |

Alert rules: [`files/payment-alerts.rules.yml`](./deploy/helm/payment-app/files/payment-alerts.rules.yml) (PSP
unknown-outcome ratio, PSP p95, undecryptable payloads, decline ratio, job stalled, manual review, job errors,
expired operations, API 5xx). Dashboard: [`files/payment-dashboard.json`](./deploy/helm/payment-app/files/payment-dashboard.json).
Both are deployed by the chart as a `PrometheusRule` and a Grafana sidecar ConfigMap, with a `PodMonitor`
(`monitoring.*`, off by default: they need the Prometheus Operator CRDs).

## Roadmap

- [x] Hexagonal domain, AES-256-GCM payload, PSP routing port + sandbox connector
- [x] PostgreSQL schema (Flyway), DB-enforced idempotency, operation journal
- [x] Unit, architecture and Testcontainers integration tests
- [x] ADRs, `CLAUDE.md`, `AI.md`
- [x] Multi-stage `Dockerfile`, app service in `docker-compose.yml`
- [x] Kubernetes manifests on `kind` (Deployment, Service, ConfigMap, Secret, probes, limits)
- [x] Observability: Micrometer business metrics, Prometheus alert rules, Grafana dashboard (logs are already ECS
  JSON), see [Observability](#observability)
- [x] GitHub Actions: Maven verify, Helm chart checks, Terraform fmt / validate / test / plan / apply, gitleaks history scan
- [ ] CI image build, push to ACR and deployment
- [ ] SQL performance: 1M+ rows, merchant reporting queries, index + `EXPLAIN ANALYZE` before/after
- [x] Reconciliation job for stale `INITIATED` payments and unresolved pending follow-ups (replay with the same PSP
  idempotency key, [ADR-0004](./docs/adr/0004-psp-call-outside-transaction.md))
- [x] PSP status lookup for payments too old to replay: found outcome applied, never-processed ones expired
  (`reconciliation_timeout`), manual review only for PSPs without lookup
- [ ] Outbox for back-office operations
- [x] Helm chart ([`deploy/helm/payment-app`](./deploy/helm/payment-app)) and Terraform for Azure: AKS, PostgreSQL,
  Key Vault, ACR ([`deploy/terraform`](./deploy/terraform), [ADR-0006](./docs/adr/0006-azure-target-infrastructure.md))
- [ ] ArgoCD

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
