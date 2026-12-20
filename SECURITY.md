# Security Policy

To report a security issue, please use [g.co/vulnz](https://g.co/vulnz).

The Google Security Team will respond within 5 working days of your report on g.co/vulnz.

We use g.co/vulnz for our intake, and do coordination and disclosure here using GitHub Security Advisory to privately discuss and fix the issue.

## Production Hardening and Deployment Tradeoffs

This repository is a reference framework for Apigee X and Apigee Hybrid. Core runtime invariants (such as Google IAM tenant isolation, Vertex AI inference path enforcement, cross-project boundary checks, fail-closed model RBAC, masked `private.*` credential handling, fail-closed Model Armor scanning, uncompressed response enforcement, and safe `scripts/sync-personas.sh` URL encoding) are enforced by default.

Before deploying to production, operators should review and harden the following quickstart defaults:

1. **Upstream Provider Secrets (PropertySets, `private.*` Variables, and DebugMask)**
   - Vertex AI models authenticate with Apigee's native `<GoogleAccessToken>` service account flow and require no static API keys in `values.yaml`.
   - For external third-party providers, the shipped templates read static secrets from Apigee PropertySets / embedded JavaCallout properties (populated from `auth.token` / `gateway.openai_api_key` or `auth.token_ref` / `*_api_key_ref`) and copy them into `private.*` flow variables at runtime so live outbound headers and bearer tokens are masked in Apigee Debug/Trace sessions.
   - Note that Apigee PropertySets and embedded JavaCallout properties are stored unencrypted inside the deployed proxy revision bundle, and this repository does not ship a `KeyValueMapOperations` policy by default. Inline `auth.token` and `gateway.openai_api_key` values in `values.yaml` are intended for quickstart and development environments only: never commit production API keys to Git, configure Apigee environment DebugMask rules if you store secrets in PropertySets, and for strict encrypted-at-rest secret management in production add an Apigee Encrypted KVM with a custom `KeyValueMapOperations` step loading keys into `private.*` variables referenced via `auth.token_ref` or `*_api_key_ref`.

2. **Enterprise IdP Verification (`idp_jwt` vs. `idp_opaque`)**
   - Prefer `features.auth.idp_jwt` (cryptographic JWKS signature validation with mandatory `issuer` and non-wildcard `audience`) for production enterprise IdP federation.
   - The `features.auth.idp_opaque` path performs an OIDC `GET /userinfo` lookup (`SC-VerifyIdpOpaqueToken.yaml`) with Bearer authentication and a cleared payload for quickstart compatibility (it does not send RFC 7662 POST introspection payloads). When using opaque tokens, configure `auth_idp_opaque_audience` and `auth_idp_opaque_required_scopes` to bind tokens to this gateway, or switch to `features.auth.idp_jwt` for production workloads. If the upstream IdP response omits `exp`/`expires_in`, the gateway caps the imported Apigee OAuth token TTL at `auth_idp_opaque_no_exp_max_ttl_ms` (default `60000` ms / 60 seconds).

3. **Streaming Model Armor Sync, Concurrency, and Quota Guardrails**
   - `features.model_armor.strict_stream_sync`, `features.quotas.preflight_prompt_guard`, and `features.quotas.stream_prompt_checkpoint` default to `false` in `values.yaml` to preserve lowest time-to-first-token (TTFT) during quickstart testing.
   - Set `strict_stream_sync: true` whenever Model Armor is enabled in production so SSE wire frames are held until `SMR-SanitizeModelResponse` approves each chunk. Set `preflight_prompt_guard: true` and `stream_prompt_checkpoint: true` in production to enforce pre-flight prompt token budgets and disconnect-resistant streaming quota accounting.
   - When `features.rate_limits.concurrency.enabled: true` is configured, `RQ-ReleaseConcurrencySlot` is guarded with `ratelimit.Q-ConcurrencyLimit.failed != true` so rejected requests never release another caller's slot. Unary requests, error responses, fallback-recovered responses, and faulted streams release slots immediately on completion; because Apigee `<EventFlow>` does not support `ResetQuota`, active 200 OK SSE streams retain their slot through the rolling `concurrency.ttl_minutes` window rather than releasing prematurely at Chunk 0 (increase `ttl_minutes` to `5` if long-lived 5-minute streams must hold a slot for their entire duration).

4. **Outbound Upstream and Multimodal Host Allowlists**
   - Outbound HTTPS validation (`GlobMatcher.isSafeUpstreamHttpsUrl`) blocks IP literals, private/internal DNS suffixes (`.internal`, `.local`, `.localhost`, `.svc`, `.cluster.local`, `.home.arpa`, `.arpa`), non-443 ports, and percent-encoded path traversal by default.
   - For strict egress control on external BYO model endpoints and multimodal media URLs (`fileData.fileUri` / `image_url`), explicitly configure `features.security.allowed_upstream_hosts` and `features.security.allowed_media_hosts` in `values.yaml`.
