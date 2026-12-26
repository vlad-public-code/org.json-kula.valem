---
title: Security model
parent: Deployment
nav_order: 5
description: "Authentication, authorization, and network-egress surfaces — and their limits."
redirect_from:
  - /reference/security-model.html
---

# Security model

How authentication, authorization, and the network-egress surfaces work in the as-built system —
and their current limits.

---

## Authentication

`valem-api` ships a single-shared-key gate (`SecurityConfig`):

- **`valem.api.key` set** → every request must carry `Authorization: Bearer <key>`;
  all authenticated callers receive the same `ROLE_API`. There is no per-user identity.
- **`valem.api.key` blank/absent** → **open mode**: all requests permitted, warning logged.
  Intended for development only.

**Exception — health probes.** `GET /actuator/health` and `/actuator/info` are always reachable
without the API key (the `ApiKeyFilter` bypasses them and authorization permits them) so orchestrator
liveness/readiness checks work. `/actuator/metrics` and `/actuator/prometheus` remain behind the key.

Security headers (HSTS, frame-deny, content-type-options) are applied in all modes; CSRF is
disabled (stateless bearer API, no cookies). The key is compared with `MessageDigest.isEqual`
(constant-time), so the comparison does not leak key length or matching-prefix length via timing.

## Authorization

There is **no per-field authorization**. Access is a single coarse gate: any caller past the
`valem.api.key` check (or any caller in open mode / inside the deployment perimeter) may read,
mutate, and evolve **every** field of every model. Field-level RBAC (`fieldAccess`, `X-Roles`,
read/write roles) was removed — it was self-asserted and never an enforced boundary. See
[configuration.md](configuration.md) for the access gate.

What the core offers instead is two small seams, not an authorization system: an opaque **actor** on writes
(REST header `X-Valem-Actor`, MCP argument `actor`) recorded in the audit, and an **`AuthorizationHook`** an
embedder installs to refuse writes (403 with a structured reason). **Valem does not authenticate the actor.**
Anyone who can reach the API can claim any actor, so a trusted reverse proxy or auth filter must set or
overwrite the header and strip client-supplied copies. See
[Actor and authorization hook](../extending/actor-and-authorization.md).

## Audit trail integrity

The audit trail is **hash-chained, not tamper-proof**. Each record carries `prevHash` and
`hash = SHA-256(prevHash + "\n" + canonical(record))`; `GET /models/{id}/audit/verify` recomputes the chain.

What the chain **does** show: that records in the middle of the trail were not edited, removed, reordered or
inserted *without* also recomputing every later hash. An accidental corruption or a naive edit shows up as a
broken link at a specific `sequence`.

What it does **not** prove:

- **The hash is unkeyed.** There is no secret. Anyone who can write the store can rewrite a record and recompute
  every hash after it; the result verifies as valid.
- **There is no external anchor.** Nothing outside the store pins what the head of the chain was. Truncating the
  tail (dropping the newest records) or rewriting the last record(s) leaves a chain that is internally consistent,
  so `verify` reports `valid: true`.
- **It says nothing about who wrote a record.** The `actor` field is whatever the caller claimed (see above), and
  it is part of the hash only so that changing it later is detected.

Recommended mitigation (guidance, not implemented in core): **publish or sign the chain head externally**. On a
schedule, or on each write you care about, read the newest record's `(sequence, hash)` and store it somewhere the
audit store's operator cannot rewrite: a signed log line in a separate system, a write-once bucket, a transparency
log, or a signature with a key held outside the deployment. To verify, compare the externally held
`(sequence, hash)` with the record now at that `sequence` and run `verify` from genesis. That closes tail
truncation and last-record rewrites, which the chain alone cannot. A keyed chain (HMAC with a key the store
operator does not hold) is the stronger option and is a possible future change; it is not done today.

## WebSocket

The handshake is authenticated by a query-param token (browsers cannot set headers on the WS
handshake): clients connect with `?token=<apiKey>`, validated by a `HandshakeInterceptor` against
`valem.api.key` (constant-time). A missing/invalid token is rejected with HTTP 401. When no
API key is configured the handshake is open (development mode), mirroring REST.

Allowed origins come from `valem.websocket.allowed-origins` (comma-separated); when unset the
endpoint is **same-origin only**. The previous `setAllowedOrigins("*")` default is removed, closing
the cross-site WebSocket-hijacking vector. Configure `*` explicitly only for development.

### Residual risk: the token travels in the URL

Because the browser WebSocket API cannot set request headers on the handshake, the API key is passed
as the `?token=` query parameter. Query strings are commonly written to proxy/load-balancer access
logs and browser history, so the key can be captured there even though the connection itself is TLS.
Mitigations for a hardened deployment:

- Terminate the WebSocket behind a proxy that strips or does not log query strings.
- Prefer a **short-lived handshake ticket** over the long-lived API key: mint a single-use,
  short-TTL token from an authenticated REST call and present *that* as `?token=`, so a leaked URL
  exposes only an already-expired ticket rather than the standing key. (Not yet implemented.)
- Rotate `valem.api.key` if a handshake URL is known to have been logged by an untrusted hop.

## Outbound network egress

### LLM web-fetch (`web_fetch` tool)
`WebFetchTool` guards SSRF during spec generation: https/http only; **every** resolved address
(all A/AAAA records) is validated and blocked when it falls in loopback / private (RFC 1918) /
link-local / multicast / shared-space (100.64/10) / IPv6 unique-local (`fc00::/7`) ranges;
IPv4-mapped IPv6 (`::ffff:a.b.c.d`) is unwrapped and re-checked as IPv4; redirects are not followed;
HTML is stripped to text; a per-session call cap applies; URL credentials are sanitized in logs.
The host is re-resolved and re-validated immediately before the request to narrow the DNS-rebinding
window (java.net.http exposes no resolver hook to fully pin the connection while preserving TLS
hostname verification, so a microsecond TOCTOU residue remains — disable with
`valem.llm.web-fetch.enabled=false` in fully untrusted environments).

### Legacy `actions` — removed, not merely restricted
The `actions` section is removed from the spec format entirely; effects (executor `caller`/`server`/
`llm`/`timer`/plugin) are the only egress surface. `ModelSpec`'s constructor rejects any spec that
still carries a non-empty `actions` array outright (no per-target inspection — the field itself is
gone), with a message pointing at the effects migration.

### Pluggable effect kinds — egress guard does not extend to plugins
`EgressGuard` (SSRF/private-IP blocking, `valem.effects.allow-private-ips`) and the response-size
cap (`valem.effects.max-response-bytes`) are wired only into the built-in `server` executor
(`HttpEffectExecutor`). A third-party `EffectKind`/`EffectExecutor` plugin (discovered via
`ServiceLoader`, routed by `CompositeEffectExecutor`) performs its own I/O with **no platform-enforced
SSRF or response-size guard** — that responsibility falls entirely to the plugin author. Only install
effect-kind plugin jars from trusted sources, and use `valem.effects.kinds.enabled` to allowlist
which discovered kinds may actually run.

### Inherited-effect approval (multi-tenant branching)
When a model is branched from a template owned by a *different* owner (see composition/branching in
[model-spec-format.md](../reference/model-spec-format.md)), any inherited effect whose executor is not `caller`
(i.e. it does outbound I/O) is quarantined: inert until the new owner explicitly approves it. This is
enforced by `EffectApprovalRegistry`, keyed to the effect's canonical `definitionHash` so any edit to
the effect's executable bytes re-quarantines it. Same-owner and branch-authored effects always run —
only cross-owner inheritance is gated. Policy is `valem.authz.inherited-effects`
(`approve` default — quarantine until approved via `POST /models/{id}/effects/{effectId}/approve`;
`allow` — no gating; `deny` — inherited cross-owner effects never dispatch). Pending effects are
listed at `GET /models/{id}/effects/pending`. See
[configuration.md](configuration.md).

## Resource limits

- **Blobs:** explicit servlet multipart caps (`spring.servlet.multipart.max-file-size` /
  `max-request-size`) plus a per-blob cap (`valem.blob.max-bytes`, 413 on exceed). The
  in-memory store buffers the upload in heap; set `valem.blob.max-total-bytes` to bound total
  heap usage — over-budget uploads are **rejected** (413), not evicted, since content-addressed
  refs must not vanish. Prefer the filesystem store for large payloads.
- **Mutations:** `valem.mutation-queue-size` (default 10) bounds concurrent mutations per
  model; excess returns 429.
- **Per-IP rate limiting:** an optional sliding-window filter (`valem.rate-limit.enabled`,
  off by default) caps requests per client IP and returns HTTP 429 + `Retry-After` over the limit.
  It honours a single `X-Forwarded-For` hop, so only enable it behind a trusted proxy.
