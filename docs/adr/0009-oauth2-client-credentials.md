# ADR-0009 — Consumer authentication: OAuth2 client credentials (JWT resource server)

- Status: accepted
- Date: 2026-12-03

## Context
Consumers (the e-commerce checkout, the merchant back-office) authenticated with a static `X-Api-Key` whose SHA-256 is
in the configuration (ADR-0002, roadmap phase 2 item 1). That is fine for a laptop and wrong for AKS: a long-lived
shared secret per consumer, rotated by hand, valid from anywhere, and a hash list to ship through Key Vault. The target
identity provider is Entra ID (ADR-0006), whose **client credentials** flow gives each consumer application an
app registration, short-lived access tokens (about one hour), **app roles** in the `roles` claim, and rotation or
revocation without touching this service. mTLS was the other option; it is ingress / mesh configuration rather than
application code, carries no app role and no per-consumer registration to revoke.

## Decision
1. **JWT resource server, per channel chain.** Both consumer chains (and the `/api/**` catch-all) accept
   `Authorization: Bearer <JWT>` (only that header: no query or form parameter). The filter, the ProblemDetails and the
   `ConsumerPrincipal` are the existing ones, so controllers, the BOLA checks (merchant from the principal, 404 for
   another merchant's payment) and the rate limiter are unchanged.
2. **Token validation** (`payment.security.jwt.*`, validated at startup):
   - **RS256 only**: the header is checked first (`none`, HS256 with the public key as secret, RS384... are refused
     before any key lookup, and the decoder is pinned to RS256 as a second line);
   - **issuer** exact string match; **audience** must be contained in `aud`; **`exp` required**, `exp` / `nbf` with a
     configurable clock skew (default 60 s, at most 5 min);
   - keys from a **`jwk-set-uri`**, https required (plain http only for localhost, the test issuer). No OIDC discovery:
     the application starts without network. The key source is Nimbus' `JWKSourceBuilder`: cached 1 h with a 15 s
     refresh timeout and refresh-ahead, **rate limited** (an unknown key id triggers at most one refetch per 30 s: 50
     forged tokens with random `kid`s cost one fetch, they cannot turn the service into a request amplifier against
     the identity provider), **outage tolerant** (the last good key set is served for 6 h when the endpoint is down:
     valid tokens keep working), retriever with 2 s connect / 5 s read timeouts, a 100 KiB size limit and no redirect.
     If no key set is available at all the token is refused (401, reason `jwks_unavailable`); the cause class (never
     its message) is logged once per outage, not per request. Only key-source failures get that label: a rate-limited
     refetch for an unknown `kid` is a plain `invalid_token`;
   - **application tokens only**: a token with an `scp` claim (delegated permissions of a signed-in user) is refused,
     and so is one whose `oid` differs from `sub` (Microsoft: equal in app-only tokens). A user who holds an app role
     through an assignment must not become a consumer.
   Entra ID v2 values: issuer `https://login.microsoftonline.com/<tenant>/v2.0`, keys
   `https://login.microsoftonline.com/<tenant>/discovery/v2.0/keys` (`login.microsoftonline.com` is already in the
   egress allow-list, ADR-0006). **Audience = the API registration's client id (a GUID)**: a v2 access token carries
   that, not the `api://...` application ID URI (that form belongs to v1 tokens; the API registration must have
   `accessTokenAcceptedVersion` = 2). An issuer ending in `/v2.0` with an `api://` audience fails the startup, because
   it would refuse every token.
3. **Token -> consumer.** `payment.consumers[i].client-id` is the OAuth2 client (app registration) of the consumer entry.
   The token's `azp` (Entra v2), or `appid` (v1) when `azp` is absent, must equal it exactly. The principal (consumer id,
   channel, **merchant**) is that configuration entry. Unknown client: 401.
   **The merchant is not a claim.** A claim is whatever the issuer puts in the token: custom claims need extra Entra
   configuration (optional claims, claims mapping policy), differ between tenants, and a mistake there (or an app role
   given to the wrong registration) would silently move a consumer onto another merchant's payments. A configured
   mapping fails closed (an unregistered client is refused), is reviewed with the code, and keeps the rule of ADR-0002
   ("the merchant scope comes from the credential's registration, never from what the caller sends"). A test sends
   `merchant_id` claims and checks they are ignored.
4. **App roles.** `payments.authorize` for ECOMMERCE consumers, `payments.manage` for MERCHANT_BO consumers (`roles`
   claim, exact match). The channel authority is granted only with the role. Without it: 403 `wrong_channel` (same body
   as a consumer on the wrong channel, `WWW-Authenticate: Bearer error="insufficient_scope"`, the WARN log says
   `missing_role`). A consumer whose client holds the other channel's role is refused the same way. The app roles
   are declared with `allowedMemberTypes: ["Application"]` only (no user or group can be assigned them).
5. **API keys only in profile `local`, and `local` cannot run in AKS.** Outside `local` the API key filter and provider are not registered:
   `X-Api-Key` is an unauthenticated request (401, log reason `api_key_not_accepted`, challenge `Bearer` only). The
   startup **fails** outside `local` if the JWT settings are missing, if a consumer has no `client-id`, or if a consumer
   still carries `api-key-sha256`. Failing was chosen over "ignore and warn once": a leftover hash means someone believes
   a key still works (or a rollback to old values), and a warning in the logs of a pod that starts anyway is not seen
   until the first 401 incident. The chart renders client ids and the JWT settings and refuses an `apiKeyFile` with
   profile `azure` (same change). Profile `local` is also refused together with `azure`, and inside a Kubernetes pod
   (`KUBERNETES_SERVICE_HOST`) unless `payment.allow-local-on-k8s=true` (the kind manifest sets it): a wrong profile
   list must not bring API keys and the demo seed to AKS.
6. **Errors and logs.** 401 `unauthenticated` with `WWW-Authenticate: Bearer realm="payment-gateway"` (+
   `error="invalid_token"` when a token was presented, `invalid_request` for a malformed header; never a description,
   never the token); the body does not say why. The WARN log has the method, sanitized path, remote address and a
   reason code (`expired`, `wrong_issuer`, `wrong_audience`, `unsupported_alg`, `invalid_token`, `unknown_client`...);
   for an unknown client also its client id, only once the signature is verified. Never the token, never another claim.
7. **Rate limiting** runs after authorization as before: a 401 or 403 consumes no token, a consumer is limited by id
   whatever credential it used.

## Consumer credentials and revocation (operating rules)
- A consumer application on AKS authenticates to Entra ID with a **federated credential (Workload Identity)**, never a
  client secret; outside AKS with a **certificate**. Client secrets are forbidden (enforce with an app management
  policy on the tenant): a secret is exactly the long-lived shared secret this ADR removes.
- **Revocation** = disable the consumer's service principal, or remove its app role assignment or its credential.
  Access tokens already issued stay valid until `exp` (60-90 minutes in Entra ID by default), plus the 60 s skew:
  revocation is not instant.
- "Assignment required" on the API's enterprise application is **defense in depth**, not the boundary. The boundary is
  the `roles` check together with the `client-id` list of this service: a token is accepted only for a registered
  client that holds the channel's role.
- Who can grant the app roles or add credentials to a consumer registration can mint tokens for a consumer: Application
  Administrator, Cloud Application Administrator, Privileged Role Administrator and the owners of the app
  registrations. Keep that set small, and **monitor the Entra audit log** for role assignments, credential additions,
  owner changes and consent grants on these registrations (PCI DSS 7.2 access by need, 8.6 application accounts, 10.2
  audit logs of changes to access).

## Consequences
- + No shared secret to store, rotate or leak for consumers; Entra ID handles key rotation (JWKS) and revocation
  (disable the app registration; tokens already issued live until `exp`, about one hour).
- + The authorization model is unchanged (channel authority, principal, 404 for other merchants).
- + Locally nothing changes: API keys and the seeded demo keep working in profile `local`; a local issuer is only used
  by the tests.
- − A consumer needs an Entra app registration, an app role assignment and a `client-id` entry per consumer; adding a
  merchant is a configuration change and a deployment, as before.
- − The `azp` / `appid` mapping trusts the issuer to give `payments.*` roles to the right app registrations only. The
  role assignment (admin consent) is the real authorization decision: it must be restricted to the registrations of the
  `client-id` list, and `Assignment required` set on the API's enterprise application.
- − The chart's Entra app registrations (Terraform) do not exist yet: the placeholders of `values-azure-*.yaml` must
  be filled from them; the `API-KEY-SHA256-*` Key Vault secrets are no longer read and can be deleted.
- − No `idtyp=app` check (an optional Entra claim that has to be enabled on the registration); `scp` and `oid == sub`
  cover delegated tokens meanwhile.
- − Key set unavailable AND no cached set (cold start during an outage, or past the 6 h tolerance) means 401 for every
  consumer (not 503); the `jwks_unavailable` reason and the logged cause class say why.
- − The refresh-ahead executor of the key source is not shut down with the application context (process end only).

## Next steps (not done yet)
- Terraform: Entra ID app registrations (API with `accessTokenAcceptedVersion` 2 and app roles
  `payments.authorize` / `payments.manage` with `allowedMemberTypes: ["Application"]`, one registration per consumer with
  a federated credential, assignment required, tenant app management policy against client secrets), outputs for the
  chart placeholders, deletion of the `API-KEY-SHA256-*` Key Vault secrets.
- Startup / config checks from the review: issuer must not be `common` / `organizations` / `consumers` (multi-tenant
  issuers), and the `jwk-set-uri` host must be the issuer's host.
- `iat` maximum age (refuse tokens issued long ago even if `exp` is far).
- Metric by reason for rejected tokens + alerts (spike of `unknown_client`, `invalid_token`, `jwks_unavailable`).
- Sender-constrained tokens (mTLS-bound or DPoP) so that a stolen token alone is not enough.
- App instance property lock on the API registration (`servicePrincipalLockConfiguration`) and a conditional access
  policy for workload identities (trusted locations / risk).
- Local profile only: refuse a request that carries both `X-Api-Key` and a bearer token (today both are evaluated).
- `idtyp=app` check once the optional claim is enabled; distinct 503 for an unreachable key set if the 401 confuses.
