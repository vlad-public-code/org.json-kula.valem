---
title: Actor and authorization hook
parent: Extending
nav_order: 6
description: "Decision record: an opaque actor on writes, a versioned audit hash, and a pre-write AuthorizationHook SPI."
---

# Actor and authorization hook
{: .no_toc }

Status: accepted. Core still has no users, logins or roles. It gains two generic seams: an opaque **actor** carried on
writes into the audit trail, and a pre-write **authorization hook** that a deployment (or plugin) can implement.

## Context

`AuditRecord` records *what* changed and through which `source` (`client`, `patch`, `foldback`, ...), but not *on whose
behalf*. And nothing lets an embedder refuse a write before it happens: any caller that can reach `mutate` can write any
field. Both gaps matter to anyone who builds a multi-party process on Valem (approvals, hand-offs), yet identity is out
of scope for the core.

## Decision

1. **Actor.** An optional, opaque `actor` string (null by default). The core never interprets, authenticates, validates
   or stores users; it only carries the string. New overloads `ModelService.mutate(id, mutations, actor)` and
   `patchMutate(id, patch, actor)` (and the same on `restore`, `evolveSpec`, `createModel`, `deleteModel`) take it. Every
   old signature stays and means "no actor". Engine-originated writes (fold-back, effect bookkeeping, watches, links,
   cards) carry **no actor**; a hook tells them apart by `source`.
2. **Audit record.** `AuditRecord` gains a nullable `actor`. Every store persists the whole record as JSON, so the
   field round-trips with no schema change, and old rows without it read back as null.
3. **Versioned audit hash.** See below.
4. **Authorization hook.** `AuthorizationHook.authorize(WriteRequest)` returns an `AuthorizationDecision` (allow, or deny
   with a structured reason `{code, message, path?}`). Default is allow-all, i.e. today's behaviour.
5. **Not in core: roles.** The original plan said role hints would be "surfaced in the effective schema". That is
   dropped: the core surfaces no role or permission concept. A hook implementation reads whatever extension sections of
   the spec it likes (`ModelSpec.extensions()`) and decides.

## Source vocabulary

`WriteRequest.source` is one of exactly these (constants in `WriteSources`). The same string is the `source` of the
audit record the write produces.

| `source` | What it is | Actor | Other fields |
|---|---|---|---|
| `client` | a caller's `mutate` (REST, MCP, console, Java API) | caller's | paths and values |
| `patch` | a caller's RFC 6902 patch | caller's | paths and values the patch translates to |
| `restore` | a caller's snapshot restore | caller's | path `$`, the snapshot's base document |
| `evolve` | a caller's spec evolution | caller's | `specChange` (before and after), backfill paths and values |
| `init` | model creation | caller's | `specChange` (before is null, after is the new spec) |
| `delete` | model deletion, asked **before** anything is removed | caller's | no paths |
| `foldback` | an effect result folded back | none | applied or cancelled writes; `effectId` names the effect |
| `effect-status` | effect bookkeeping: the `statusPath` phase writes (`in_flight`, `failed`, `blocked`, `denied`, ...) | none | the status paths; `effectId` names the effect (null only for a writer that does not know it) |
| `watch` | a composition watch folding a watched value into its source model | none | `response.set` writes and the watch status |
| `link` | an effect writing into *another* model through a model link | none | the link's target path; `origin` names the writing model |
| `card` | a stored-model-card write by the card runtime | none | the card's mutations |

Engine sources exist so that a policy which denies `client` can still let the engine's own bookkeeping through, and
so that the audit trail says what really wrote. Before this vocabulary, every engine-originated write went through the
plain `mutate` and looked like an anonymous client write.

Derived values and `defaultValues` seeding are **engine consequences** of an allowed write (or of `init`), not actor
writes: they never reach the hook and are not in `paths`.

## Audit hash format (versioned, backwards compatible)

The hash of a record is `SHA-256(prevHash + "\n" + canonical(record without prevHash/hash))`, where `canonical` is the
sorted-key compact JSON of the record with null fields omitted (`@JsonInclude(NON_NULL)`).

- A record with `actor == null` has no `actor` key in that JSON, so its hash input is **byte-for-byte what it was before
  the field existed**. Every chain written before this change verifies unchanged (pinned by a golden-hash test).
- A record with a non-null `actor` has the extra member `"actor":"<value>"` in the canonical JSON (a labelled, JSON-string
  encoded field: unambiguous, cannot collide with another field, escaping handled by the JSON encoder; pinned by a test
  with quotes, backslashes and JSON fragments in the actor). Changing, adding or removing the actor of such a record
  changes its hash and breaks `verifyAudit` from that record on.
- A chain may mix both kinds of record.

Why not a side-car field outside the hash: an attacker with store access could then re-attribute a write undetected,
which defeats the point of recording the actor.

### What the chain proves, and what it does not

The chain is **hash-chained, not tamper-proof**. It shows that a record in the middle of the trail was not edited,
removed, reordered or inserted without recomputing every later hash. It does **not** show that the trail is intact:

- the hash is **unkeyed** SHA-256, so anyone who can write the store can rewrite a record and recompute the rest of the
  chain, and the result verifies;
- there is **no external anchor**, so dropping the newest records (tail truncation) or rewriting the last record(s) is
  not detected;
- the `actor` is a claim, not an authenticated identity.

Recommended mitigation (guidance only; neither is implemented in core): **publish or sign the chain head hash outside
the store**, on a schedule or per write that matters (`(sequence, hash)` of the newest record, written to a system the
store's operator cannot rewrite), and compare it on audit. An embedder can do that from an `AuditSink` (it sees every
record as it is appended) and by re-reading the head through `AuditReader.verify`. A keyed chain (HMAC with a key the
store operator does not hold) is a possible later hardening and is deliberately not done now. See
[Audit trail integrity]({% link deployment/security-model.md %}#audit-trail-integrity).

## Hook contract

- `AuthorizationHook` lives in `valem-service` (no Spring). Default: allow-all. Set it with
  `ModelService.setAuthorizationHook(hook)`; with no explicit hook the service uses the first `AuthorizationHook` found by
  `ServiceLoader` (a `META-INF/services` entry), as for `EffectKind`. In the Spring layer (`valem-api`) an
  `AuthorizationHook` bean, if present, is installed on the `ModelService` and wins over a ServiceLoader provider. The
  source in force is logged at INFO at startup; several ServiceLoader providers log a WARN (only the first is used).
  `setAuthorizationHook(null)` means **allow-all** (it is how an embedder turns policy off, and it discards a discovered
  hook): never pass a value that can be null by accident.
- `WriteRequest(modelId, actor, source, paths, values, origin, specChange, effectId)` (the older 5- and 7-argument constructors remain).
  `paths` are canonical addresses (`$.a.b[0]`) in write order, `values` maps each to the value being written. It
  carries no merged state: a hook decides from the request alone.
  - `origin`: for a `link` write, the id of the model whose effect performed it; null otherwise.
  - `effectId`: for `foldback` (and `effect-status` where the writer knows it) the id of the effect performing the
    write; null for every other source. Set by the engine from `completeFoldback(modelId, effectId, ...)`, never by a
    caller. It lets a rule name WHICH effect may fold back into a guarded path: without it, a rule that allows
    `foldback` lets every effect of the host write that path. Only the effect *id* is carried, not the executor kind;
    a policy that needs the kind reads the spec. Other executors' phase writes (`in_flight`, `failed`) carry the id of
    their own effect.

    **Trust boundary.** The effect id is asserted by the engine's own executors. A plugin or MCP provider is trusted code
    inside the process and could call `ModelService.mutate(..., effectId)` or `completeFoldback(...)` with any id (or
    none); providers do not get that API (see [the provider facade]({% link extending/mcp-tool-providers.md %})), but a
    plugin executor does. So a rule keyed on `effectId` must **fail closed**: treat a null or unknown id on
    `foldback`/`effect-status` as "not an effect I know" and deny, as the reference hook in
    `FoldbackEffectIdTest#a_hook_that_treats_a_null_or_unknown_effect_id_as_unknown_fails_closed` does.
    `WriteRequest.equals/hashCode` include `effectId`; nothing in the repository uses a `WriteRequest` as a map or set key
    or serialises it (checked by grep), so the change affects only direct equality comparisons in tests.
  - `specChange`: `SpecChange(before, after)` full specs for `evolve` and `init` (before is null for `init`), so a policy
    can see a stripped constraint, a new effect or a changed extension section; null for other sources.
  - `leafPaths()` expands object and array values (and a `$` root write) into leaf paths.
  - `touches(pathPrefix)` is true when the write could change that path or anything under it. It is conservative:
    a write to an ancestor (a container, `$`, or the array parent a patch rewrites) counts, because it replaces what
    lies below. **A policy keyed on a path must use `touches`/`leafPaths`, not the raw `paths`**, or it can be bypassed by
    writing `$.order` instead of `$.order.status`.
- It is called **before** the write is applied, so a denial changes nothing and audits nothing. The caller gets an
  `AuthorizationDeniedException` carrying the structured reason. REST answers `403` with the reason JSON; MCP answers a
  tool error carrying the reason.
- **Fail closed.** A hook that throws, or returns null, denies with code `authorization-hook-error`; the cause is logged,
  not returned to the caller.
- **Fast, no I/O, no re-entry.** The hook runs under the model lock (except for `init`, asked before the model exists).
  It must be fast and must not do I/O or block. There is no enforced time budget: a slow hook stalls every writer of the
  model, and on a host with one carrier thread the whole service. A write attempted from inside a hook on the same
  thread is refused (a `ThreadLocal` guard, fail closed with `authorization-hook-error`).
- Order within a write: authorization, then schema validation, then constraints. A write that is both unauthorized and
  invalid is reported as unauthorized. For `evolve` the new spec is computed first (the hook must see it); an evolution
  that cannot be applied is still reported as unauthorized when the hook refuses.

### Which write paths ask the hook

| Path | Asked | `source` |
|---|---|---|
| `mutate` | yes | `client` |
| `patchMutate` | yes (skipped for an empty patch) | `patch` |
| `completeFoldback` | yes, when it has writes | `foldback` |
| effect bookkeeping (`setPhase`, unroutable/blocked marks) | yes | `effect-status` |
| watch fold | yes | `watch` |
| link write into another model | yes (asked of the *target*) | `link` |
| stored-model-card write | yes | `card` |
| `evolveSpec` | yes | `evolve` |
| `restore` | yes | `restore` |
| `createModel` | yes, before registration | `init` |
| `deleteModel` | yes, before anything is removed, under the model lock (the persisted spec/state and the registry entry are removed only after the service allowed it) | `delete` |
| `loadModel` | exempt (startup rehydration, not a write) | - |
| Derived recomputation, timers, effect dispatch | exempt (consequences of an allowed write) | - |

### Asking without writing

`ModelService.previewAuthorization(id, actor, source, values, effectId)` returns the hook's decision for a write that
does not happen: nothing is written or audited. It takes the same path as a real write (canonical addresses, fail
closed). It covers authorization only, so schema and constraints may still refuse the real write. `init` and `evolve`
are rejected, because their decision depends on a spec change. MCP tool providers can call it through `ctx.models()`,
also from a `readOnly` tool. A remote `ModelOperations` cannot answer and throws.

### Delete: options, listener, persisted delete, races

`ModelService.deleteModel(id, actor, DeleteOptions)` is the one place every caller goes through (REST, MCP, console,
Java API). `deleteModel(id)` and `deleteModel(id, actor)` use `DeleteOptions.DEFAULT`.

```java
public record DeleteOptions(boolean deleteAudit) {
    public static final DeleteOptions DEFAULT = new DeleteOptions(false);   // keep the audit trail
    public static DeleteOptions withAudit() { return new DeleteOptions(true); }
}

public interface DeleteListener {
    void onDeleted(String modelId);
    default void onDeleted(String modelId, DeleteOptions options) { onDeleted(modelId); }   // ModelService calls this one
}
```

**What each route removes.**

| Route | Model + persisted spec/state | Audit trail |
|---|---|---|
| REST `DELETE /models/{id}` (passes `DeleteOptions.withAudit()`) | yes | **yes** |
| MCP `delete_model`, console `delete`, Java `deleteModel(id[, actor])` | yes | **no, retained** |
| Denied delete | nothing | nothing |

The audit trail is the append-only record of what happened, so only the explicit administrative route (REST) removes
it; a listener decides from `options.deleteAudit()`. **Bug fix:** before this change a delete through MCP or the console
left the persisted *spec* behind, so the deleted model came back at the next restart; every route now removes the spec
and state. (An intermediate revision also made every route delete the audit; that is corrected here.)

**Ordering and atomicity.** Under the model's own lock, in this order: authorization hook, `SpecPersister.delete`,
removal from the registry. The id's *lifecycle lock* is held for the whole delete, listeners included, and
`createModel` of the same id takes it too, so a same-id create waits and can never have its spec, snapshot or audit
wiped by the delete (and the id stays taken while the persisted data is removed). Every write path that takes the model
lock (`mutate`, `patchMutate`, `restore`, `evolveSpec`, `completeFoldback`, timers) first checks that its runtime is
still the registered one; a write that waited behind a delete is rejected with `ModelNotFoundException`, so nothing is
persisted or audited after a delete (no resurrection). `reconcileEffects` on a deleted model is a no-op.

**A failed persisted delete is thrown, not swallowed.** `SpecPersister.delete` runs before the model leaves the registry;
if it throws, the delete is aborted with `ModelDeleteFailedException` (logged at ERROR with the model id), the model
stays registered and persisted, and the delete can simply be retried (it is idempotent). There is no tombstone list: a
model that still exists is the retry marker. The Spring layer's persister now propagates store `IOException`s for this
reason (a retained audit trail in the same directory is not an error for the filesystem store).

**Listeners.** Fired once, after the runtime was removed and the persister succeeded, while the lifecycle lock is held.
A denied or aborted delete fires nothing. A throwing listener is logged and does not affect the delete or the others.
A listener must not create or delete models itself.

### Denied fold-back

A fold-back the policy refuses must not leave the effect `in_flight`, because reconcile would re-drive it forever. The
effect shell catches the denial and writes the terminal phase **`denied`** (`error` = reason code and message) to the
effect's `statusPath` through an `effect-status` write; reconcile and the stuck-effect check never re-drive `denied`. A
genuinely new input still fires the effect through the normal edge path. A policy that wants workflow machinery to keep
working allows `foldback` and `effect-status`.

### Known limits

- **Confused deputy through links.** A `link` write is made by the engine for a source model's effect and carries **no
  actor**: the originating client's actor is not propagated, because the write runs later on another thread and the
  client may be long gone. A policy for `link` writes must therefore be explicit about `origin` (which models may write
  here), not about who started the chain.
- **Ordering of checks (m1, m2).** Some validations run before the hook and so can answer an unauthorized caller with a
  validation error (unknown model, malformed body, a mutate-queue slot is taken before the hook is asked). Likewise
  `delete` of an unknown model is "not found" for everyone. Known, accepted: they leak existence at most.
- **The hook sees the request, not the state.** Policies that need current state (for example "only while the gate is
  open") belong in constraints, not in the hook.
- **Engine consequences are invisible.** Derived values, defaults and cascading effects are results of an allowed write.
- **`AuditSink`s must carry the actor.** The default actor-carrying `record` throws for a non-null actor so a sink
  cannot silently drop the attribution; `ModelService` also refuses an actor-attributed write before committing when the
  sink does not override it. Override both methods.

## Transport

- **REST.** Optional header `X-Valem-Actor` on mutate, patch, restore, evolve, create, delete and the AI evolve endpoints.
  One value, at most 256 characters, printable only, no comma: a longer, control-character, non-printable or
  comma-joined (repeated header) value is `400`. (So an actor id cannot contain a comma.)
- **MCP.** Optional string argument `actor` on `mutate`, `patch_model`, `restore`, `evolve_spec`, `create_model` and
  `delete_model`. A non-string `actor` is an error, never silently "no actor".
- **Java client.** `ValemClient.withActor(actor)` returns a client that sends the header.
- **TypeScript client.** Not done.

{: .warning }
> **The core does not authenticate.** `X-Valem-Actor` and the MCP `actor` argument are whatever the caller says. Anyone
> who can reach the API can claim any actor. In a real deployment a trusted reverse proxy or an authentication filter
> must **set or overwrite** the header from the verified identity (and strip any client-supplied value) before the
> request reaches Valem. Do not rely on the actor for security unless that is in place.

## Consequences

- Old callers, stores, clients and specs are unaffected.
- The audit `source` of effect bookkeeping, watches, links and cards is now `effect-status`, `watch`, `link`, `card`
  (it used to read `client`).
- A policy keyed on `source == "client"` no longer catches engine writes, which is the point; a deny-by-default policy
  must list the engine sources it wants to allow.
