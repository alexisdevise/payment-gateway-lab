# ADR-0005 — AI-assisted delivery: worker, reviewer and security architect loop

- Status: accepted
- Date: 2026-11-27

## Context
Infrastructure and delivery layers (Terraform, Helm, CI) are generated with Claude Code. A single agent that writes
and then checks its own work tends to confirm its own assumptions. On a payment workload, an unreviewed IaC or CI
change can expose a secret, widen a permission or open a network path; that is worse than an application bug.

## Decision
Every infrastructure / delivery batch (Terraform, Helm, CI, cluster) runs through an orchestrated loop of subagents. The main Claude Code session is the orchestrator.

| Role | Access | Responsibility |
|---|---|---|
| **Worker** | read / write | Implements the batch, runs `fmt`, `validate`, `terraform test` (and `helm lint` if available). Keeps its context across iterations. |
| **Reviewer** | read-only | Correctness and quality: bugs, broken tests, drift from existing conventions, `CLAUDE.md` rules. Re-runs the checks itself. |
| **Security architect** | read-only | Zero-trust and payment angle: secrets in state, outputs, values or CI; least-privilege RBAC (Key Vault, AcrPull, federated identity, CI OIDC permissions); network exposure, egress, NetworkPolicy, pod hardening; CI supply chain (actions pinned by SHA, protected prod environment); gaps against PCI-DSS. |

Loop:
1. The worker delivers the batch.
2. Reviewer and security architect review **in parallel**, each finding rated **blocking**, **important** or **minor**.
3. The orchestrator merges both reports, removes duplicates and rejects false positives.
4. The worker fixes blocking and important findings and re-runs the checks.
5. Reviewers start **fresh** each iteration (no memory of the previous round): they judge the current files, and
   check that fixes did not break anything else.

Exit: an iteration with no blocking finding, or **3 iterations maximum**. Blocking findings left after the third
round go to the human instead of looping. Remaining minor findings are listed in the final summary.

The three roles are defined as Claude Code subagents in [`.claude/agents/`](../../.claude/agents/)
(`worker`, `reviewer`, `security-architect`): scope, read-only rules, checks to run and report format.

Guardrails for all agents: no commit, no branch switch, no tool installation; the worker stays within the batch
scope. Since batch 3 it may change `src/` when the batch needs it (the `domain` package stays framework-free,
`./mvnw test` must pass); `deploy/k8s/` and the running `payment` namespace stay out of scope. The orchestrator re-runs the tests and reads the diff before reporting.
The human reviews and commits.

## Consequences
- + Independent eyes on every change, with a dedicated security pass suited to a payment workload.
- + Each round is traceable: findings, fixes and what was left out are reported.
- − Slower and more tokens than a single pass.
- − Reviewers are still the same model family: this complements human review, it does not replace it.
