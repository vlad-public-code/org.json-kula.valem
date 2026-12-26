package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.tracked_json.json_patch.JsonPatch;
import org.json_kula.tracked_json.json_patch.JsonPatchException;
import org.json_kula.valem.core.blob.BlobStore;
import org.json_kula.valem.core.blob.NoSuchBlobException;
import org.json_kula.valem.core.engine.ConstraintEvaluator;
import org.json_kula.valem.core.engine.DerivationTrace;
import org.json_kula.valem.core.engine.ExpressionCache;
import org.json_kula.valem.core.engine.ModelRuntime;
import org.json_kula.valem.core.engine.SpecVerifier;
import org.json_kula.valem.core.engine.VerificationReport;
import org.json_kula.valem.core.engine.SchemaStateChecker;
import org.json_kula.valem.core.graph.CompiledModel;
import org.json_kula.valem.core.graph.GraphProjection;
import org.json_kula.valem.core.graph.ModelGraph;
import org.json_kula.valem.core.graph.ModelSpecCompiler;
import org.json_kula.valem.core.graph.ModelSpecValidator;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.graph.SpecExpressions;
import org.json_kula.valem.core.engine.LibraryCache;
import org.json_kula.valem.core.model.LibraryLayer;
import org.json_kula.valem.core.model.LibrarySpec;
import org.json_kula.valem.core.model.BlobRef;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.ModelState;
import org.json_kula.valem.core.state.Snapshot;
import org.json_kula.valem.view.engine.EvaluatedComponent;
import org.json_kula.valem.view.engine.EvaluatedView;
import org.json_kula.valem.view.engine.ViewEvaluator;
import org.json_kula.valem.view.engine.ViewExpressions;
import org.json_kula.valem.view.model.ViewDefinition;
import org.json_kula.valem.view.model.ViewSpec;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Pure-Java service layer for Valem model operations.
 *
 * <p>Extracted from the Spring controllers so the same business logic can be used
 * by the REST API and the console application without duplication.
 *
 * <p>Individual {@link ModelRuntime} instances are not thread-safe; this class
 * synchronises on each runtime for all operations that touch non-thread-safe structures:
 * mutating ops (mutate, patchMutate, restore, evolveSpec) and reads that either write
 * during evaluation (getState, getFieldValue — LAZY derivations) or iterate non-concurrent
 * collections (getHistory, explain — ArrayDeque/ArrayList written under the same lock).
 *
 * <p>Each model has a bounded semaphore with {@code mutationQueueCapacity} permits.
 * A mutation request that cannot acquire a permit (queue full) immediately throws
 * {@link MutationQueueFullException} rather than blocking indefinitely.
 */
public class ModelService implements ModelOperations, ChangeSubscribable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ModelService.class);

    // Unsupported component/view properties (e.g. LLM-hallucinated fields) are dropped rather
    // than rejecting the whole viewDefinition.
    private static final ObjectMapper VIEW_MAPPER = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final ModelRegistry registry;
    private final BlobStore     blobStore;
    private final int           mutationQueueCapacity;
    private final int           maxModels;

    /**
     * One server-lifetime expression cache shared by every model this service registers, plus the
     * validation and self-test passes that precede registration. Compiled JSONata expressions are
     * immutable and stateless, so sharing is safe, and it means each distinct expression string is
     * compiled at most once across the whole process — including across reloads of the same example
     * and across models that share an expression. Bounded (LRU) internally; eviction just recompiles.
     */
    private final ExpressionCache expressionCache = new ExpressionCache();

    private static final int  QUEUE_MAX_MODELS = 10_000;
    private static final long QUEUE_IDLE_TTL_H = 1;

    private final Cache<String, Semaphore> mutationQueues = Caffeine.newBuilder()
            .maximumSize(QUEUE_MAX_MODELS)
            .expireAfterAccess(QUEUE_IDLE_TTL_H, TimeUnit.HOURS)
            .build();

    /**
     * Trust-layer verification reports, keyed by {@code modelId@specVersion}. The report is a pure
     * function of the spec, so a version-scoped cache is always correct — an {@code evolveSpec} bumps
     * the version and lands on a fresh key, so a stale report is never served. Running the self-tests
     * compiles the spec (expensive javac round-trip, even with the shared expression cache), so this
     * makes repeat badge views free. Never persisted; rebuilt from spec after eviction/redeploy.
     */
    private final Cache<String, VerificationReport> verificationReports = Caffeine.newBuilder()
            .maximumSize(QUEUE_MAX_MODELS)
            .expireAfterAccess(QUEUE_IDLE_TTL_H, TimeUnit.HOURS)
            .build();

    public ModelService(ModelRegistry registry, BlobStore blobStore) {
        this(registry, blobStore, 10, 1000);
    }

    public ModelService(ModelRegistry registry, BlobStore blobStore, int mutationQueueCapacity) {
        this(registry, blobStore, mutationQueueCapacity, 1000);
    }

    public ModelService(ModelRegistry registry, BlobStore blobStore,
                        int mutationQueueCapacity, int maxModels) {
        this.registry              = registry;
        this.blobStore             = blobStore;
        this.mutationQueueCapacity = mutationQueueCapacity;
        this.maxModels             = maxModels;
    }

    /**
     * Returned by mutation methods; bundles the pipeline result, a consistent post-mutation
     * snapshot, and the mutations that were applied (for incremental persistence).
     *
     * <p><b>The {@code snapshot} is read-only.</b> To avoid a redundant deep copy on the mutation hot
     * path (audit CPU-4/T2.3) it aliases the very {@link Snapshot} instance retained by the model's
     * {@code ModelHistory}, so mutating its document would corrupt the point-in-time (<code>?at=</code>)
     * history record. Callers must treat it as an immutable view; deep-copy it first if they need to
     * modify it.
     */
    public record MutationOutcome(
            ModelRuntime.MutationResult result,
            Snapshot snapshot,
            Map<String, JsonNode> appliedMutations) {}

    /**
     * Hook invoked, under the model's lock, immediately after a mutation commits, so the ordered
     * mutation log cannot be written out of order under concurrency. The {@code mutatedAt}
     * timestamp is captured inside the lock too. Implementations must handle their own errors
     * (log + degrade); a thrown exception would propagate to the caller and fail the request.
     */
    @FunctionalInterface
    public interface MutationPersister {
        void persist(String modelId, Map<String, JsonNode> appliedMutations, Instant mutatedAt);
    }

    private volatile MutationPersister mutationPersister;

    /** Registers the persistence hook (or {@code null} to disable). Used by the API layer. */
    public void setMutationPersister(MutationPersister persister) {
        this.mutationPersister = persister;
    }

    /**
     * Hook invoked, under the model's lock, after a model's <b>spec</b> is first stored
     * ({@link #createModel}) or changed ({@link #evolveSpec}), so a host can persist it. This is what lets
     * a model created programmatically (e.g. by a plugin effect executor calling {@code createModel})
     * survive a restart without each plugin re-implementing spec persistence.
     * {@code baseline} is the post-seeding snapshot on create (always supplied, so a model with no
     * root {@code $} default still has a baseline to restore) and {@code null} on evolution. Not invoked
     * by {@link #loadModel}. Implementations must handle their own errors (log + degrade).
     */
    @FunctionalInterface
    public interface SpecPersister {
        void persist(String modelId, ModelSpec spec, Snapshot baseline);

        /**
         * Called once after a model was deleted ({@link ModelService#deleteModel}, whichever caller asked), so a
         * host removes the persisted spec/state. Runs under the model's lock, after the authorization hook allowed
         * the delete and BEFORE the runtime leaves the registry, so no same-id create or write can interleave.
         * Not called for a denied delete. An implementation that cannot remove the persisted data must THROW:
         * the delete is then aborted ({@link ModelDeleteFailedException}), the model stays registered and the
         * delete can be retried, instead of the model silently resurrecting at the next restart. Must be
         * idempotent. Default: nothing.
         */
        default void delete(String modelId) {}
    }

    /** Observer of completed model deletions; see {@link #addDeleteListener}. */
    @FunctionalInterface
    public interface DeleteListener {
        /** The model with this id was deleted and its persisted entry (if a persister is installed) removed. */
        void onDeleted(String modelId);

        /**
         * As {@link #onDeleted(String)}, also carrying what the caller asked to be removed (for example
         * {@link DeleteOptions#deleteAudit()}). {@link ModelService} always calls this one; the default delegates
         * to {@link #onDeleted(String)}, so an existing listener keeps working and simply ignores the options.
         */
        default void onDeleted(String modelId, DeleteOptions options) {
            onDeleted(modelId);
        }
    }

    private final java.util.concurrent.CopyOnWriteArrayList<DeleteListener> deleteListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Registers a listener fired after a model was deleted through {@link #deleteModel} (the one place every
     * caller - REST, MCP, console, Java API - goes through). It runs after the authorization hook allowed the
     * delete, after the runtime was removed and the {@link SpecPersister} was told, outside the model lock.
     * A listener that throws is logged and does not affect the delete or other listeners. A denied or failed
     * delete (unknown model, persisted data not removable) fires nothing. Listeners run while the id's lifecycle
     * lock is held, so a same-id create waits for them (a listener cleaning up "its" id can never wipe a newly
     * created model's data); a listener must therefore not create or delete models itself. Use it to delete artifacts derived from the model.
     */
    public void addDeleteListener(DeleteListener listener) {
        if (listener != null) deleteListeners.add(listener);
    }

    /** Removes a listener added with {@link #addDeleteListener}; unknown listeners are ignored. */
    public void removeDeleteListener(DeleteListener listener) {
        deleteListeners.remove(listener);
    }

    private void fireDeleted(String id, DeleteOptions options) {
        for (DeleteListener l : deleteListeners) {
            try { l.onDeleted(id, options); }
            catch (RuntimeException e) { log.warn("delete listener failed for '{}': {}", id, e.toString()); }
        }
    }

    /**
     * Per-id lifecycle lock (striped): serialises create and delete of the same id, delete listeners included,
     * so a same-id create cannot interleave between a delete's removal and its cleanup. Always taken BEFORE a
     * model's own monitor, never inside it.
     */
    private final java.util.concurrent.locks.ReentrantLock[] lifecycleLocks = newLifecycleLocks();

    private static java.util.concurrent.locks.ReentrantLock[] newLifecycleLocks() {
        var locks = new java.util.concurrent.locks.ReentrantLock[64];
        for (int i = 0; i < locks.length; i++) locks[i] = new java.util.concurrent.locks.ReentrantLock();
        return locks;
    }

    private java.util.concurrent.locks.ReentrantLock lifecycleLock(String id) {
        return lifecycleLocks[(id.hashCode() & 0x7fffffff) % lifecycleLocks.length];
    }

    /**
     * Called first inside every {@code synchronized (rt)} block that writes. A delete removes the runtime from
     * the registry while holding that same monitor, so "still the registered instance" is the removed flag: a
     * mutation, fold-back, timer or evolution that waited on the lock behind a delete is rejected here and can
     * neither persist nor audit anything after the delete.
     */
    private void assertLive(String id, ModelRuntime rt) {
        if (registry.find(id).orElse(null) != rt) {
            throw new ModelNotFoundException(id, "deleted");
        }
    }

    private volatile SpecPersister specPersister;

    /** Registers the spec-persist hook (or {@code null} to disable; default none). Used by the API layer. */
    public void setSpecPersister(SpecPersister persister) {
        this.specPersister = persister;
    }

    /** The baseline is a Supplier so the deep-copy snapshot is only built when a persister is installed. */
    private void persistSpecUnderLock(String id, ModelSpec spec, java.util.function.Supplier<Snapshot> baseline) {
        SpecPersister p = specPersister;
        if (p == null) return;
        try { p.persist(id, spec, baseline.get()); }
        catch (RuntimeException e) { log.warn("spec persister failed for '{}': {}", id, e.toString()); }
    }

    /**
     * Hook invoked, under the model's lock, immediately after a mutation commits, carrying the full
     * cycle result (mutations, re-evaluated derivations, traces, flags, effects) so the shell can
     * append a durable, append-only {@code AuditRecord}. Runs in the same lock hold as
     * {@link MutationPersister}, so audit order matches commit order. Implementations must handle
     * their own errors (log + degrade); a thrown exception would fail the request.
     */
    @FunctionalInterface
    public interface AuditSink {
        void record(String modelId, String modelVersion, String source,
                    Map<String, JsonNode> mutations,
                    ModelRuntime.MutationResult result, Instant at);

        /**
         * As above, also carrying the caller's opaque {@code actor} (nullable). A sink that stores the actor
         * overrides this method. The default serves actor-less writes (it delegates to the old method) but
         * THROWS for a non-null actor: silently dropping the attribution from the audit trail is worse than
         * refusing the write. {@link ModelService} checks this before applying an actor-attributed write, so
         * the failure happens before anything is committed.
         *
         * @throws UnsupportedOperationException if {@code actor} is non-null and this sink does not override
         */
        default void record(String modelId, String modelVersion, String source, String actor,
                            Map<String, JsonNode> mutations,
                            ModelRuntime.MutationResult result, Instant at) {
            if (actor != null) {
                throw new UnsupportedOperationException("AuditSink " + getClass().getName()
                        + " does not override the actor-carrying record(...) and would drop the actor");
            }
            record(modelId, modelVersion, source, mutations, result, at);
        }

        /** True when this sink overrides the actor-carrying {@code record}, i.e. keeps the actor. */
        default boolean carriesActor() {
            try {
                return getClass().getMethod("record", String.class, String.class, String.class, String.class,
                        Map.class, ModelRuntime.MutationResult.class, Instant.class)
                        .getDeclaringClass() != AuditSink.class;
            } catch (NoSuchMethodException | SecurityException e) {
                return false;
            }
        }
    }

    private volatile AuditSink auditSink;

    /** Registers the durable-audit hook (or {@code null} to disable). Used by the API layer. */
    public void setAuditSink(AuditSink sink) {
        this.auditSink = sink;
    }

    /**
     * Read seam for the durable audit trail — the symmetric counterpart to {@link AuditSink}. Returns
     * already-serialised {@link JsonNode} (mirroring {@link #getView}'s rationale: the audit record's
     * durable shape lives in the persistence layer, so the service carries the resolved tree rather
     * than coupling to that type). {@code null} reader ⇒ audit querying is unavailable (embedded with no
     * audit wiring, or a store-less deployment).
     */
    public interface AuditReader {
        /** Records touching {@code pathPrefix} within the time window, newest-first, capped at {@code limit}. */
        JsonNode query(String modelId, String pathPrefix, Instant from, Instant to, int limit);
        /** The audit hash-chain verification result for {@code modelId}. */
        JsonNode verify(String modelId);
    }

    private volatile AuditReader auditReader;

    /** Error code of the denial produced when the {@link AuthorizationHook} throws or returns null. */
    public static final String HOOK_ERROR_CODE = "authorization-hook-error";

    private volatile AuthorizationHook authorizationHook = AuthorizationHook.discover();

    /** Re-entrancy guard: set while a hook is running on this thread. */
    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<>();

    /**
     * Installs the pre-write policy hook. Without a call the first {@code ServiceLoader}-discovered
     * {@link AuthorizationHook} is used, else allow-all; the Spring layer installs an {@code AuthorizationHook}
     * bean through this method (a bean wins over a ServiceLoader provider). The choice is logged at INFO.
     *
     * <p><b>{@code null} means allow-all</b>, deliberately: it is how an embedder switches policy off. It also
     * silently discards a hook discovered through {@code ServiceLoader}, so a deployment that relies on a hook
     * should never pass a value that can be null.
     *
     * <p><b>Contract.</b> The hook runs under the model lock and must be fast, do no I/O and never block: a
     * slow hook holds every writer of that model (and, on a host with one carrier thread, the whole service).
     * It must not call back into {@code ModelService}: a re-entrant write attempted from a hook on the same
     * thread is refused (fail closed, code {@value #HOOK_ERROR_CODE}).
     */
    public void setAuthorizationHook(AuthorizationHook hook) {
        this.authorizationHook = hook == null ? AuthorizationHook.ALLOW_ALL : hook;
        log.info("AuthorizationHook: {} (installed explicitly, e.g. Spring bean)",
                hook == null ? "allow-all" : hook.getClass().getName());
    }

    /** The hook currently in force (never null). */
    public AuthorizationHook authorizationHook() { return authorizationHook; }

    private void authorizeUnderLock(String modelId, String actor, String source, Map<String, JsonNode> values) {
        authorizeUnderLock(modelId, actor, source, values, null, null);
    }

    /**
     * Asks the hook to approve a write before anything is applied. A denial, a hook exception or a null answer
     * throws {@link AuthorizationDeniedException} (fail closed); the caller holds the model lock, so the model
     * is untouched. {@code values} is copied: the hook cannot alter the real write.
     */
    private void authorizeUnderLock(String modelId, String actor, String source, Map<String, JsonNode> values,
                                    String origin, WriteRequest.SpecChange specChange) {
        authorizeUnderLock(modelId, actor, source, values, origin, specChange, null);
    }

    private void authorizeUnderLock(String modelId, String actor, String source, Map<String, JsonNode> values,
                                    String origin, WriteRequest.SpecChange specChange, String effectId) {
        if (Boolean.TRUE.equals(IN_HOOK.get())) {
            log.error("re-entrant write from inside an AuthorizationHook for model '{}' (source {}); refused",
                    modelId, source);
            throw new AuthorizationDeniedException(modelId, source, new AuthorizationDecision.Reason(
                    HOOK_ERROR_CODE, "re-entrant write from an authorization hook; write refused", null));
        }
        AuthorizationHook hook = authorizationHook;
        if (hook == AuthorizationHook.ALLOW_ALL) return;
        java.util.List<String> paths = new java.util.ArrayList<>();
        Map<String, JsonNode> copy = new java.util.LinkedHashMap<>();
        if (values != null) {
            for (Map.Entry<String, JsonNode> e : values.entrySet()) {
                String canonical = org.json_kula.valem.core.state.PathConverter.toCanonicalAddress(e.getKey());
                paths.add(canonical);
                copy.put(canonical, e.getValue() == null ? null : e.getValue().deepCopy());
            }
        }
        AuthorizationDecision decision;
        IN_HOOK.set(Boolean.TRUE);
        try {
            decision = hook.authorize(new WriteRequest(modelId, actor, source, paths, copy, origin, specChange, effectId));
        } catch (RuntimeException | Error e) {
            log.error("AuthorizationHook threw for model '{}' (source {}); denying the write", modelId, source, e);
            throw new AuthorizationDeniedException(modelId, source, new AuthorizationDecision.Reason(
                    HOOK_ERROR_CODE, "authorization hook failed; write refused", null));
        } finally {
            IN_HOOK.remove();
        }
        if (decision == null) {
            log.error("AuthorizationHook returned null for model '{}' (source {}); denying the write", modelId, source);
            throw new AuthorizationDeniedException(modelId, source, new AuthorizationDecision.Reason(
                    HOOK_ERROR_CODE, "authorization hook gave no decision; write refused", null));
        }
        if (!decision.allowed()) {
            throw new AuthorizationDeniedException(modelId, source, decision.reason());
        }
    }

    /**
     * Asks the {@link AuthorizationHook} in force whether a write of {@code values} WOULD be allowed, on the same
     * path as a real write (canonical addresses, fail closed), without writing or auditing anything. The answer
     * covers authorization only: schema and constraints may still refuse the write, and the policy may change
     * before a real one.
     *
     * @param source   one of {@link WriteSources}, except {@code init} and {@code evolve}: their decision depends
     *                 on a spec change this method does not take
     * @param effectId the effect a {@code foldback} or {@code effect-status} write would come from, else {@code null}
     * @throws ModelNotFoundException   if the model does not exist
     * @throws IllegalArgumentException if the source is unknown, or {@code init} or {@code evolve}
     */
    @Override
    public AuthorizationDecision previewAuthorization(String id, String actor, String source,
                                                      Map<String, JsonNode> values, String effectId) {
        if (source == null || !WriteSources.PREVIEW_SOURCES.contains(source)) {
            throw new IllegalArgumentException("source must be one of " + new java.util.TreeSet<>(WriteSources.PREVIEW_SOURCES)
                    + ", got '" + source + "'");
        }
        ModelRuntime rt = requireRuntime(id);
        synchronized (rt) {
            assertLive(id, rt);
            try {
                authorizeUnderLock(id, actor, source, values, null, null, effectId);
                return AuthorizationDecision.allow();
            } catch (AuthorizationDeniedException e) {
                return new AuthorizationDecision(false, e.reason());
            }
        }
    }

    /** Registers the audit read hook (or {@code null} to disable audit querying). */
    public void setAuditReader(AuditReader reader) {
        this.auditReader = reader;
    }

    /**
     * Refuses, before anything is committed, an actor-attributed write whose audit sink would silently drop
     * the actor (it does not override the actor-carrying {@code record}).
     */
    private void requireActorCapableSink(String actor) {
        AuditSink s = auditSink;
        if (actor != null && s != null && !s.carriesActor()) {
            throw new UnsupportedOperationException("AuditSink " + s.getClass().getName()
                    + " does not override the actor-carrying record(...); refusing an actor-attributed write "
                    + "that the audit trail would record without its actor");
        }
    }

    /**
     * Appends a durable audit record under the caller-held model lock. No-op when no sink is
     * registered or the cycle produced no writes (e.g. an empty patch).
     */
    private void auditUnderLock(ModelRuntime rt, String id, String source, String actor,
                                Map<String, JsonNode> mutations,
                                ModelRuntime.MutationResult result, Instant at) {
        AuditSink s = auditSink;
        if (s != null && result != null && mutations != null && !mutations.isEmpty()) {
            s.record(id, rt.model().spec().version(), source, actor, mutations, result, at);
        }
    }

    /**
     * Post-commit change notification for in-process consumers (e.g. a composition <b>watch</b> that
     * folds one model's value into another). Fires under the changed model's lock, so listeners MUST NOT
     * call back into any model synchronously — hand off to another thread (upholds the single-lock
     * invariant). Distinct from the WebSocket broadcast (which the controller does for client mutations
     * only); this also fires for fold-back commits.
     */
    @FunctionalInterface
    public interface ChangeListener {
        void onChange(String modelId, ModelRuntime.MutationResult result);
    }

    private final java.util.List<ChangeListener> changeListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Registers a change listener; returns a handle whose {@code close()} deregisters it. */
    public AutoCloseable addChangeListener(ChangeListener listener) {
        changeListeners.add(listener);
        return () -> changeListeners.remove(listener);
    }

    /**
     * {@link ChangeSubscribable}: fires {@code onChange} with the model id after each committed cycle for
     * {@code modelId}. In embedded mode the only mutator is the caller, so this mainly closes the loop
     * for remote/paired facades; provided uniformly so the MCP subscribe path works in every mode.
     */
    @Override
    public AutoCloseable subscribeChanges(String modelId, java.util.function.Consumer<String> onChange) {
        return addChangeListener((id, result) -> {
            if (id.equals(modelId)) onChange.accept(id);
        });
    }

    private void notifyChange(String id, ModelRuntime.MutationResult result) {
        if (changeListeners.isEmpty() || result == null) return;
        for (ChangeListener l : changeListeners) {
            try { l.onChange(id, result); }
            catch (RuntimeException e) { log.warn("change listener failed for '{}': {}", id, e.toString()); }
        }
    }

    /**
     * Post-commit notification that a model's <b>spec</b> (not just state) changed via
     * {@link #evolveSpec}. Same contract as {@link ChangeListener}: fires under the evolved model's
     * lock, so listeners MUST NOT call back into any model synchronously — hand off to another
     * thread. Registering here (rather than broadcasting per evolve endpoint) is what guarantees
     * every evolve entry point — REST, AI-assisted, streaming — notifies subscribers identically.
     */
    @FunctionalInterface
    public interface EvolveListener {
        void onEvolve(String modelId, ModelSpec evolved);
    }

    private final java.util.List<EvolveListener> evolveListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Registers an evolve listener; returns a handle whose {@code close()} deregisters it. */
    public AutoCloseable addEvolveListener(EvolveListener listener) {
        evolveListeners.add(listener);
        return () -> evolveListeners.remove(listener);
    }

    private void notifyEvolve(String id, ModelSpec evolved) {
        for (EvolveListener l : evolveListeners) {
            try { l.onEvolve(id, evolved); }
            catch (RuntimeException e) { log.warn("evolve listener failed for '{}': {}", id, e.toString()); }
        }
    }

    /**
     * Executes a server-effect request emitted by a model's reactive cycle. The core emits the
     * request as data (no I/O); the executor (in the api shell) performs the I/O <b>asynchronously</b>
     * and folds any response back via {@link #mutate}. It must not fold back synchronously — the sink
     * fires while the model lock is held, so an inline {@code mutate} would nest transactions.
     */
    @FunctionalInterface
    public interface EffectExecutor {
        void submit(String modelId, org.json_kula.valem.core.engine.EffectRequest request);
    }

    private volatile EffectExecutor effectExecutor;

    /** Registers the effect executor (or {@code null} to disable). Used by the API layer. */
    public void setEffectExecutor(EffectExecutor executor) {
        this.effectExecutor = executor;
    }

    /** Registers the per-model effect sink so emitted requests reach the executor with their model id. */
    private void wireEffects(String id, ModelRuntime runtime) {
        EffectExecutor ex = effectExecutor;
        if (ex != null) {
            runtime.setEffectSink(req -> ex.submit(id, req));
        }
    }

    /**
     * Re-drives any effect left {@code pending}/{@code in_flight} on the given model (e.g. a timer
     * an executor paused because no client was watching). Silently a no-op if the model does not exist
     * (or no longer does) — callers such as a WebSocket reconnect hook should not fail on a stale id.
     *
     * @return the number of effects re-driven
     */
    public int reconcileEffects(String id) {
        ModelRuntime rt = registry.find(id).orElse(null);
        if (rt == null) return 0;
        synchronized (rt) {
            if (registry.find(id).orElse(null) != rt) return 0;   // deleted meanwhile
            return rt.reconcileEffects();
        }
    }

    /**
     * Atomically resolves and applies an effect's fold-back under the model lock (keyed compare-and-swap):
     * re-evaluates the effect against current state and, per the verdict, applies {@code appliedWrites}
     * (still current), applies {@code cancelledWrites} (trigger no longer holds), or discards and re-fires
     * for the now-current value (superseded). Doing resolve + apply + re-fire in one lock hold prevents a
     * newer input from being lost between the check and the write. Called by the shell executors.
     *
     * @return the verdict, so the executor can log/observe the outcome
     */
    public org.json_kula.valem.core.engine.EffectDispatcher.FoldbackDecision completeFoldback(
            String id, String effectId, JsonNode firedKey,
            Map<String, JsonNode> appliedWrites, Map<String, JsonNode> cancelledWrites) {
        ModelRuntime rt = requireRuntime(id);
        acquireMutationSlot(id);
        try {
            synchronized (rt) {
                assertLive(id, rt);
                var decision = rt.resolveFoldback(effectId, firedKey);
                Map<String, JsonNode> writes = switch (decision) {
                    case CURRENT    -> appliedWrites;
                    case CANCELLED  -> cancelledWrites;
                    case SUPERSEDED -> Map.of();
                };
                if (writes != null && !writes.isEmpty()) {
                    authorizeUnderLock(id, null, WriteSources.FOLDBACK, writes, null, null, effectId);   // engine-originated: no actor
                    ModelRuntime.MutationResult result = rt.mutate(writes);
                    Instant now = Instant.now();
                    persistUnderLock(id, writes, now);
                    auditUnderLock(rt, id, "foldback", null, writes, result, now);
                    notifyChange(id, result);
                }
                if (decision == org.json_kula.valem.core.engine.EffectDispatcher.FoldbackDecision.SUPERSEDED) {
                    rt.redispatchEffect(effectId);   // trailing fire for the current value
                }
                return decision;
            }
        } finally {
            releaseMutationSlot(id);
        }
    }

    /** Persists the applied mutations under the caller-held model lock, with the in-lock timestamp. */
    private void persistUnderLock(String id, Map<String, JsonNode> mutations, Instant mutatedAt) {
        MutationPersister p = mutationPersister;
        if (p != null && mutations != null && !mutations.isEmpty()) {
            p.persist(id, mutations, mutatedAt);
        }
    }

    // ── Create ────────────────────────────────────────────────────────────────

    /**
     * Validates, compiles, and registers a new model.
     *
     * @throws ModelValidationException       if the spec fails structural validation
     * @throws ModelAlreadyExistsException    if a model with the same id is already registered
     * @throws org.json_kula.valem.core.engine.SchemaViolationException   if creation-time defaults violate the JSON schema
     * @throws ConstraintEvaluator.ConstraintViolationException if creation-time defaults trigger a ROLLBACK constraint
     */
    public void createModel(ModelSpec spec) {
        createModel(spec, null);
    }

    /**
     * As {@link #createModel(ModelSpec)}, attributing the creation to {@code actor} (opaque, nullable). The
     * {@link AuthorizationHook} is asked first with source {@code init} and no paths; on a denial nothing is
     * compiled or registered.
     */
    public void createModel(ModelSpec spec, String actor) {
        authorizeUnderLock(spec.id(), actor, WriteSources.INIT, Map.of(), null,
                new WriteRequest.SpecChange(null, spec));
        // Compile every expression of this spec in a single javac invocation up front, into the
        // shared cache. Validation, the runtime, and any self-tests below all read that same cache,
        // so each expression compiles exactly once (in this batch) instead of once per pass.
        warmExpressions(spec);

        // Skip the spec's embedded self-tests here: they are an authoring/CI concern that adds a
        // whole extra runtime + evaluation pass, not something the end-user create path needs.
        ModelSpecValidator.ValidationResult validation =
                ModelSpecValidator.validate(spec, expressionCache, /*runEmbeddedTests=*/false);
        if (!validation.isValid()) {
            throw new ModelValidationException(validation);
        }
        validateViewParses(spec);
        // Fast-path duplicate check; avoids compiling a spec we know will be rejected.
        if (registry.contains(spec.id())) {
            throw new ModelAlreadyExistsException(spec.id());
        }
        if (registry.size() >= maxModels) {
            throw new ModelLimitExceededException(maxModels);
        }

        CompiledModel model   = ModelSpecCompiler.compile(spec);
        ModelState    state   = new ModelState(model, blobStore);
        ModelRuntime  runtime = ModelRuntime.withSharedCache(model, state, expressionCache);
        wireEffects(spec.id(), runtime);

        // Register BEFORE seeding — creation-time defaults can fire effects (e.g. a $-seeded status
        // that arms a timer), and those effects fold back via mutate(), which must be able to resolve
        // this model. Atomic registration also guards two concurrent creates with the same id.
        var life = lifecycleLock(spec.id());
        life.lock();   // a delete of this id finishes (listeners included) before this create registers
        try {
            registerAndSeed(spec, runtime);
        } finally {
            life.unlock();
        }
    }

    private void registerAndSeed(ModelSpec spec, ModelRuntime runtime) {
        if (!registry.registerIfAbsent(spec.id(), runtime)) {
            throw new ModelAlreadyExistsException(spec.id());
        }
        mutationQueues.put(spec.id(), new Semaphore(mutationQueueCapacity, true));
        try {
            // A creation-time default can arm an effect (e.g. a $-seeded status that starts a timer),
            // whose fold-back reaches this same runtime via a concurrently-running mutate() call (the
            // model is already registered, above). initialize()/recomputeAllDerivations() must hold the
            // same runtime lock mutate() does, or the two can interleave mid-transaction (ModelState is
            // not thread-safe) — matching every other runtime-touching method in this class.
            synchronized (runtime) {
                // Apply creation-time defaults (a defaultValues rule with path "$" seeds the root document).
                runtime.initialize();
                // A derivation whose only dependency was never seeded/mutated (e.g. an optional boolean
                // input the caller leaves at its schema default) is never visited by dirty-propagation and
                // would otherwise stay null forever. Same guarantee loadModel() already gives a cold-loaded
                // model: recompute every EAGER derivation once so GET /state is complete from the first read.
                runtime.recomputeAllDerivations();
                // Persist spec + baseline snapshot in the same lock hold, so any mutation-log entry
                // written by a concurrent fold-back lands after them.
                persistSpecUnderLock(spec.id(), spec, runtime::snapshot);
            }
        } catch (RuntimeException e) {
            // Seeding violated the schema / a ROLLBACK constraint — undo the registration.
            registry.remove(spec.id(), runtime);
            mutationQueues.invalidate(spec.id());
            throw e;
        }
    }

    /**
     * Loads a pre-compiled model directly into the registry, optionally restoring a snapshot.
     * Bypasses validation and initialState application — intended for startup restoration.
     */
    public void loadModel(ModelSpec spec, Optional<Snapshot> existingSnapshot) {
        warmExpressions(spec);
        CompiledModel model   = ModelSpecCompiler.compile(spec);
        ModelState    state   = new ModelState(model, blobStore);
        existingSnapshot.ifPresent(state::restore);
        ModelRuntime  runtime = ModelRuntime.withSharedCache(model, state, expressionCache);
        wireEffects(spec.id(), runtime);
        // A restored snapshot may carry an empty/stale derivedCache (incremental mutation-log
        // replay persists only the base document). Recompute all EAGER derivations so the first
        // GET /state returns derived fields without requiring a mutation first.
        if (existingSnapshot.isPresent()) {
            runtime.recomputeAllDerivations();
        }
        registry.register(spec.id(), runtime);
        mutationQueues.put(spec.id(), new Semaphore(mutationQueueCapacity, true));
        // Crash recovery: re-drive any effect left pending/in_flight in the restored state. Done after
        // registration so the executor's async fold-back can resolve this model. No-op without a sink.
        synchronized (runtime) {
            runtime.reconcileEffects();
        }
    }

    // ── Mutation ──────────────────────────────────────────────────────────────

    /**
     * Applies field mutations and runs the full reactive pipeline.
     *
     * @throws ModelNotFoundException        if no model with the given id is registered
     * @throws org.json_kula.valem.core.engine.SchemaViolationException   on schema violation
     * @throws ConstraintEvaluator.ConstraintViolationException on ROLLBACK constraint violation
     */
    public MutationOutcome mutate(String id, Map<String, JsonNode> mutations) {
        return mutate(id, mutations, null);
    }

    /**
     * As {@link #mutate(String, Map)}, attributing the write to {@code actor} (opaque, nullable; never
     * authenticated here). The actor is passed to the {@link AuthorizationHook} and recorded in the audit.
     *
     * @throws AuthorizationDeniedException if the hook refuses the write (nothing changes)
     */
    public MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor) {
        return mutate(id, mutations, actor, WriteSources.CLIENT, null);
    }

    /**
     * As {@link #mutate(String, Map, String)} for an engine-originated write that names its own
     * {@linkplain WriteSources source} ({@code effect-status}, {@code watch}, {@code link}, {@code card}) so a
     * policy can tell it from a client write. Engine writes pass a {@code null} actor.
     */
    public MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor, String source) {
        return mutate(id, mutations, actor, source, null);
    }

    /**
     * As above, also naming the {@code origin}: the id of the model whose effect performs the write (set for
     * source {@code link}; {@code null} otherwise). Allowed sources: {@code client}, {@code effect-status},
     * {@code watch}, {@code link}, {@code card}; the other sources have their own entry points.
     *
     * @throws IllegalArgumentException if {@code source} is not one of the allowed sources
     */
    public MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor, String source,
                                  String origin) {
        return mutate(id, mutations, actor, source, origin, null);
    }

    /**
     * As above, also naming the {@code effectId} of the effect performing an {@code effect-status} write (so a
     * policy can tell which effect's bookkeeping it is); {@code null} when unknown or not applicable.
     */
    public MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor, String source,
                                  String origin, String effectId) {
        if (source == null || !WriteSources.MUTATE_SOURCES.contains(source)) {
            throw new IllegalArgumentException("source '" + source + "' is not a mutate source");
        }
        ModelRuntime rt = requireRuntime(id);
        acquireMutationSlot(id);
        try {
            synchronized (rt) {
                assertLive(id, rt);
                requireActorCapableSink(actor);
                authorizeUnderLock(id, actor, source, mutations, origin, null, effectId);
                ModelRuntime.MutationResult result = rt.mutate(mutations);
                // Persist inside the lock, with an in-lock timestamp, so concurrent mutations
                // append to the ordered log in the same order they committed in memory (F-T2).
                Instant now = Instant.now();
                persistUnderLock(id, mutations, now);
                auditUnderLock(rt, id, source, actor, mutations, result, now);
                notifyChange(id, result);
                // Reuse the snapshot captured at commit instead of taking a second deep copy (CPU-4).
                return new MutationOutcome(result, rt.lastCommittedSnapshot(), mutations);
            }
        } finally {
            releaseMutationSlot(id);
        }
    }

    /**
     * Applies a RFC 6902 JSON Patch document as a set of field mutations.
     *
     * @throws ModelNotFoundException        if no model with the given id is registered
     * @throws IllegalArgumentException      if the patch document is structurally invalid
     * @throws org.json_kula.valem.core.engine.SchemaViolationException   on schema violation
     * @throws ConstraintEvaluator.ConstraintViolationException on ROLLBACK constraint violation
     */
    public MutationOutcome patchMutate(String id, JsonNode patchDoc) {
        return patchMutate(id, patchDoc, null);
    }

    /**
     * As {@link #patchMutate(String, JsonNode)}, attributing the write to {@code actor}. The hook sees the
     * paths and values the patch translates to (source {@code patch}); an empty translation is not a write and
     * is not submitted.
     *
     * @throws AuthorizationDeniedException if the hook refuses the write (nothing changes)
     */
    public MutationOutcome patchMutate(String id, JsonNode patchDoc, String actor) {
        ModelRuntime rt = requireRuntime(id);
        acquireMutationSlot(id);
        try {
        synchronized (rt) {
            assertLive(id, rt);
            ObjectNode baseDocCopy = rt.stateView().baseDoc().deepCopy();
            JsonNode patched;
            try {
                patched = JsonPatch.compile(patchDoc).apply(baseDocCopy);
            } catch (JsonPatchException e) {
                throw new InvalidPatchException("Invalid patch: " + e.getMessage(), e);
            }
            if (!(patched instanceof ObjectNode patchedObj)) {
                throw new InvalidPatchException("Patch must produce a JSON object at root");
            }
            Map<String, JsonNode> mutations = JsonPatchTranslator.translate(patchDoc, patchedObj);
            if (mutations.isEmpty()) {
                return new MutationOutcome(
                        new ModelRuntime.MutationResult(true, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
                        rt.snapshot(), Map.of());
            }
            requireActorCapableSink(actor);
            authorizeUnderLock(id, actor, "patch", mutations);
            ModelRuntime.MutationResult result = rt.mutate(mutations);
            Instant now = Instant.now();
            persistUnderLock(id, mutations, now);
            auditUnderLock(rt, id, "patch", actor, mutations, result, now);
            notifyChange(id, result);
            return new MutationOutcome(result, rt.lastCommittedSnapshot(), mutations);
        }
        } finally {
            releaseMutationSlot(id);
        }
    }

    // ── Read ──────────────────────────────────────────────────────────────────

    public List<String> listModels() {
        return registry.allIds();
    }

    /** @throws ModelNotFoundException if the model does not exist */
    public ModelSpec getSpec(String id) {
        return requireRuntime(id).model().spec();
    }

    /** @throws ModelNotFoundException if the model does not exist */
    public ModelInfo getInfo(String id) {
        ModelRuntime rt   = requireRuntime(id);
        ModelSpec    spec = rt.model().spec();
        return new ModelInfo(spec.id(), spec.version(),
                spec.derivations().size(), spec.metaDerivations().size(),
                spec.constraints().size(), spec.effects().size());
    }

    /**
     * Returns the merged state (base + all derived values, including LAZY).
     *
     * @param at optional point-in-time; pass {@code null} for the current state
     * @throws ModelNotFoundException   if the model does not exist
     * @throws HistoryNotFoundException if {@code at} is non-null and no history entry exists at or before it
     */
    public ObjectNode getState(String id, Instant at) {
        ModelRuntime rt = requireRuntime(id);
        // Both branches need the lock:
        // - at==null: fullState() writes to derivedCache/staleLazyPaths for LAZY derivations
        // - at!=null: stateAt() iterates ModelHistory.entries (ArrayDeque, not thread-safe)
        synchronized (rt) {
            if (at != null) {
                return rt.stateAt(at)
                        .map(Snapshot::mergedDocument)
                        .orElseThrow(() -> new HistoryNotFoundException(id, at));
            }
            return rt.fullState();
        }
    }

    /**
     * Returns the effective value of a single field, evaluating LAZY derivations on demand.
     *
     * @throws ModelNotFoundException    if the model does not exist
     */
    public JsonNode getFieldValue(String id, String path) {
        ModelRuntime rt = requireRuntime(id);
        // getValue() writes to derivedCache and staleLazyPaths for LAZY derivations;
        // must not race with concurrent mutations that write the same structures.
        synchronized (rt) {
            return rt.getValue(path);
        }
    }

    /** @throws ModelNotFoundException if the model does not exist */
    public List<String> getHistory(String id) {
        ModelRuntime rt = requireRuntime(id);
        // ModelHistory.entries is an ArrayDeque; record() writes under synchronized(rt),
        // so reads must also hold the lock to avoid ConcurrentModificationException.
        synchronized (rt) {
            return rt.history().timestamps().stream().map(Instant::toString).toList();
        }
    }

    /** @throws ModelNotFoundException if the model does not exist */
    public ObjectNode getEffectiveSchema(String id, String path) {
        return requireRuntime(id).effectiveSchema(path);
    }

    /**
     * Every {@code flag} rule that fails on the current state, evaluated against the merged document.
     * Read-only: no state changes and nothing is traced.
     *
     * @throws ModelNotFoundException if the model does not exist
     */
    @Override
    public List<ConstraintEvaluator.Violation> currentFlags(String id) {
        ModelRuntime rt = requireRuntime(id);
        synchronized (rt) {
            CompiledModel model = rt.model();
            if (model.constraints().isEmpty()) return List.of();
            java.util.Set<String> all = new java.util.LinkedHashSet<>();
            model.constraints().forEach(c -> all.add("$constraint:" + c.id()));
            try {
                return new ConstraintEvaluator(rt.expressionCache())
                        .evaluate(model, rt.stateView(), all, null, rt.stateView().mergedDocument());
            } catch (ConstraintEvaluator.ConstraintViolationException e) {
                // A committed state cannot break a rollback rule; report it rather than hide it if it does.
                return e.violations();
            }
        }
    }

    /**
     * Structural dependency-graph projection for the "Why is this number?" surface — a read-only
     * lens over the compiled model (nodes, edges, levels, per-node expressions). Pure function of the
     * spec; recomputed on demand.
     *
     * @throws ModelNotFoundException if the model does not exist
     */
    public ModelGraph graph(String id) {
        ModelRuntime rt = requireRuntime(id);
        // Read-only over the immutable CompiledModel; no runtime state is touched, but hold the lock
        // for parity with the other runtime-reaching reads in this class.
        synchronized (rt) {
            return GraphProjection.project(rt.model(), id);
        }
    }

    /**
     * Trust-layer verification report for a model — the counts + per-case outcomes behind the "built
     * &amp; checked against N cases" badge (docs/sandbox/trust-layer.md). Runs the spec's embedded
     * self-tests in a throw-away runtime ({@link SpecVerifier}); read-only, a pure function of the
     * spec, cached per spec version. Never mutates the live model, its state, or effect dispatch.
     *
     * <p>The report claims only that the model's own logic is self-consistent and held for the example
     * inputs — never that any real-world figure it cites is factually correct.
     *
     * @throws ModelNotFoundException if the model does not exist
     */
    public VerificationReport verify(String id) {
        ModelRuntime rt = requireRuntime(id);
        ModelSpec spec;
        synchronized (rt) {
            spec = rt.model().spec();
        }
        // Cache key is version-scoped, so an evolveSpec never serves a stale report (fresh key).
        // The self-tests reuse the shared, warmed expression cache to avoid recompiling expressions.
        return verificationReports.get(id + "@" + spec.version(),
                k -> SpecVerifier.verify(spec, expressionCache));
    }

    /** @throws ModelNotFoundException if the model does not exist */
    public List<DerivationTrace> explain(String id, String path) {
        ModelRuntime rt = requireRuntime(id);
        // traceLog is an ArrayList; appendTraces() writes under synchronized(rt),
        // so iteration here must hold the same lock to avoid ConcurrentModificationException.
        synchronized (rt) {
            return rt.explain(path);
        }
    }

    /**
     * Durable audit trail for a model (newest-first), filtered by an optional path prefix and time
     * window. Returns an empty array when no {@link AuditReader} is registered.
     *
     * @throws ModelNotFoundException if the model does not exist
     */
    public JsonNode getAudit(String id, String pathPrefix, Instant from, Instant to, int limit) {
        requireRuntime(id);   // 404 semantics parity with the REST endpoint
        AuditReader r = auditReader;
        if (r == null) return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        return r.query(id, pathPrefix, from, to, limit);
    }

    /**
     * Verifies the tamper-evident hash chain of a model's audit trail. When no {@link AuditReader} is
     * registered, reports a valid (empty) result flagged as unavailable.
     *
     * @throws ModelNotFoundException if the model does not exist
     */
    public JsonNode verifyAudit(String id) {
        requireRuntime(id);
        AuditReader r = auditReader;
        if (r == null) {
            ObjectNode node = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            node.put("valid", true);
            node.put("recordsChecked", 0);
            node.putNull("firstBrokenSequence");
            node.put("detail", "audit not enabled for this model");
            return node;
        }
        return r.verify(id);
    }

    // ── Snapshot ──────────────────────────────────────────────────────────────

    /** @throws ModelNotFoundException if the model does not exist */
    public Snapshot snapshot(String id) {
        ModelRuntime rt = requireRuntime(id);
        // snapshot() calls baseDoc.deepCopy() — Jackson ObjectNode is not safe for
        // concurrent read while a mutation modifies it under synchronized(rt).
        synchronized (rt) {
            return rt.snapshot();
        }
    }

    /** @throws ModelNotFoundException if the model does not exist */
    public void restore(String id, Snapshot snapshot) {
        restore(id, snapshot, null);
    }

    /**
     * As {@link #restore(String, Snapshot)}, attributing it to {@code actor}. The hook is asked with source
     * {@code restore}, path {@code $} and the snapshot's base document as the value.
     *
     * @throws AuthorizationDeniedException if the hook refuses (nothing changes)
     */
    public void restore(String id, Snapshot snapshot, String actor) {
        ModelRuntime rt = requireRuntime(id);
        acquireMutationSlot(id);
        try {
            synchronized (rt) {
                assertLive(id, rt);
                if (authorizationHook != AuthorizationHook.ALLOW_ALL) {
                    Map<String, JsonNode> whole = new java.util.LinkedHashMap<>();
                    whole.put("$", snapshot == null ? null : snapshot.baseDoc());
                    authorizeUnderLock(id, actor, "restore", whole);
                }
                rt.validateAndRestore(snapshot);
            }
        } finally {
            releaseMutationSlot(id);
        }
    }

    // ── Spec evolution ────────────────────────────────────────────────────────

    /**
     * Incrementally evolves the spec without replacing state.
     *
     * @throws ModelNotFoundException   if the model does not exist
     * @throws IllegalArgumentException if the evolution produces an invalid spec
     */
    public ModelSpec evolveSpec(String id, SpecEvolution evolution) {
        return evolveSpec(id, evolution, null);
    }

    /**
     * As {@link #evolveSpec(String, SpecEvolution)}, attributing it to {@code actor}. The hook is asked first
     * with source {@code evolve}; paths and values are the evolution's backfill (the spec change itself is
     * signalled by the source).
     *
     * @throws AuthorizationDeniedException if the hook refuses (nothing changes)
     */
    public ModelSpec evolveSpec(String id, SpecEvolution evolution, String actor) {
        ModelRuntime rt = requireRuntime(id);
        acquireMutationSlot(id);
        try {
            synchronized (rt) {
                assertLive(id, rt);
                ModelSpec current = rt.model().spec();

                // The hook must see the spec change itself (a stripped constraint, a new effect), not only
                // the backfill, so the evolved spec is computed first. An evolution that cannot be applied is
                // still reported as unauthorized when the hook refuses (asked with no 'after').
                ModelSpec     evolved;
                try {
                    evolved = evolution.applyTo(current);
                } catch (RuntimeException e) {
                    authorizeUnderLock(id, actor, WriteSources.EVOLVE, evolution.backfill(), null,
                            new WriteRequest.SpecChange(current, null));
                    throw e;
                }
                authorizeUnderLock(id, actor, WriteSources.EVOLVE, evolution.backfill(), null,
                        new WriteRequest.SpecChange(current, evolved));

                // Optimistic-concurrency precondition: reject a stale read-edit-POST race.
                String expected = evolution.expectedVersion();
                if (expected != null && !expected.equals(current.version())) {
                    throw new SpecVersionConflictException(id, expected, current.version());
                }

                validateViewParses(evolved);
                // Batch-compile any expressions the evolution introduced; unchanged ones are already
                // in the shared cache, so this only pays for what actually changed.
                warmExpressions(evolved);
                CompiledModel newModel   = ModelSpecCompiler.compile(evolved);
                ModelState    newState   = rt.stateView().withModel(newModel);
                // The new runtime uses the shared server-lifetime cache directly, so expressions the
                // evolution leaves unchanged are not recompiled.
                ModelRuntime  newRuntime = ModelRuntime.withSharedCache(newModel, newState, expressionCache);
                wireEffects(id, newRuntime);

                // Backfill: seed values for new fields on the existing instance where they are
                // currently absent, so an additive (e.g. required) evolution does not leave nulls.
                // Existing values are never overwritten.
                Map<String, JsonNode> backfill = missingBackfill(newRuntime, evolution.backfill());
                if (!backfill.isEmpty()) {
                    newRuntime.mutate(backfill);     // validates against the new schema + derives
                }

                // A schema change must not strand existing state: reject up-front if the
                // carried-forward (post-backfill) document violates the new schema, rather
                // than committing state that fails its own schema.
                if (evolution.touchesSchema()) {
                    var incompatibilities = SchemaStateChecker.check(
                            evolved.schema(), newRuntime.stateView().baseDoc());
                    if (!incompatibilities.isEmpty()) {
                        throw new SchemaStateIncompatibleException(id, incompatibilities);
                    }
                }

                // Recompute all EAGER derivations so any derivation added by this evolution is
                // populated immediately (withModel only carries forward still-valid cached values).
                newRuntime.recomputeAllDerivations();

                registry.register(id, newRuntime);
                persistSpecUnderLock(id, evolved, () -> null);
                notifyEvolve(id, evolved);
                return evolved;
            }
        } finally {
            releaseMutationSlot(id);
        }
    }

    // ── View ──────────────────────────────────────────────────────────────────

    /**
     * Batch-compiles (one javac invocation) every expression {@code spec} will need: the model's own
     * plus its view's and its effects' {@code response.set}. Compiling the view's expressions here
     * rather than lazily on the first {@code GET /view} matters on a single-carrier host: that render
     * ran ~20 back-to-back javac invocations on a request virtual thread, freezing every other request
     * (health checks included) for seconds — the tic-tac-toe restart on the hosted sandbox.
     */
    private void warmExpressions(ModelSpec spec) {
        List<String> exprs = new ArrayList<>(SpecExpressions.collect(spec));
        exprs.addAll(ViewExpressions.collect(spec.viewDefinition()));
        expressionCache.warm(exprs);
    }

    /**
     * Rejects a spec whose {@code viewDefinition} cannot be parsed into the typed view records,
     * so an invalid view fails at write time (422) instead of at first render (500).
     */
    private void validateViewParses(ModelSpec spec) {
        JsonNode rawView = spec.viewDefinition();
        if (rawView == null || rawView.isNull()) return;
        try {
            VIEW_MAPPER.treeToValue(rawView, ViewDefinition.class);
        } catch (Exception e) {
            var err = new ModelSpecValidator.ValidationError(
                    "viewDefinition", "Invalid viewDefinition: " + e.getMessage(),
                    ModelSpecValidator.Severity.ERROR);
            throw new ModelValidationException(
                    new ModelSpecValidator.ValidationResult(java.util.List.of(err)));
        }
    }

    /**
     * Evaluates the view definition embedded in the model spec and returns the
     * fully resolved component tree for the requested view.
     *
     * @param id     model id
     * @param viewId view id within the definition, or {@code null} for the default view
     * @throws ModelNotFoundException if the model or view definition is absent
     */
    public EvaluatedView getEvaluatedView(String id, String viewId) {
        ModelRuntime rt = requireRuntime(id);
        JsonNode rawView = rt.model().spec().viewDefinition();
        if (rawView == null || rawView.isNull()) {
            throw new ModelNotFoundException(id + " has no viewDefinition");
        }
        return getEvaluatedViewInternal(id, viewId, rt, rawView);
    }

    /**
     * The evaluated view as a JSON tree — the {@link ModelOperations} facade shape. Equal to
     * serialising {@link #getEvaluatedView(String, String)}; carried as a tree so the CLI facade is
     * mode-neutral (a remote implementation passes the server's view JSON through unchanged).
     */
    @Override
    public JsonNode getView(String id, String viewId) {
        return VIEW_MAPPER.valueToTree(getEvaluatedView(id, viewId));
    }

    /**
     * Returns the model's library vocabulary, or {@code null} when it declares no library.
     *
     * <p>Shape: {@code { description, layers: [...], exports: [{name, kind, signature, arity,
     * origin, value?}] }}. Exports are read from the <em>compiled</em> library, so the list is what
     * an expression can actually call — not a re-parse of the definition text, which cannot know
     * which of the bound names a computed export list actually named.
     */
    @Override
    public JsonNode getLibrary(String id) {
        ModelRuntime rt = requireRuntime(id);
        LibrarySpec library = rt.model().spec().library();
        if (library == null) return null;

        ObjectNode out = VIEW_MAPPER.createObjectNode();
        if (library.description() != null) out.put("description", library.description());

        ArrayNode layers = out.putArray("layers");
        for (LibraryLayer layer : library.layers()) {
            ObjectNode l = layers.addObject();
            l.put("origin", layer.origin());
            if (layer.ref() != null)     l.put("ref", layer.ref());
            if (layer.version() != null) l.put("version", layer.version());
            if (layer.digest() != null)  l.put("digest", layer.digest());
            l.put("define", layer.define());
        }

        // Which layer an export came from: the last layer that exports the name wins, matching the
        // bind order (a later layer's export displaces an earlier one).
        Map<String, String> originByName = new HashMap<>();
        ObjectNode constantsNode = rt.model().constantsNode();
        for (LibraryLayer layer : library.layers()) {
            try {
                LibraryCache.compile(List.of(layer), constantsNode).names()
                        .forEach(name -> originByName.put(name, layer.origin()));
            } catch (RuntimeException ignored) {
                // A layer that no longer compiles cannot contribute exports; the merged maps below
                // are the authority, and validation reports the failure separately.
            }
        }

        ArrayNode exports = out.putArray("exports");
        rt.model().libraryFunctions().forEach((name, fn) -> {
            ObjectNode e = exports.addObject();
            e.put("name", name);
            e.put("kind", "function");
            String signature = fn.getFunctionSignature();
            if (signature != null) {
                e.put("signature", signature);
                int arity = signatureArity(signature);
                if (arity >= 0) e.put("arity", arity);
            }
            e.put("origin", originByName.getOrDefault(name, "local"));
        });
        rt.model().libraryConstants().forEach((name, value) -> {
            ObjectNode e = exports.addObject();
            e.put("name", name);
            e.put("kind", "constant");
            e.set("value", value);
            e.put("origin", originByName.getOrDefault(name, "local"));
        });
        return out;
    }

    /**
     * Parameter count of a {@code <params:return>} signature, or {@code -1} when it is absent or not
     * a fixed arity (variadic {@code +}, or an unparseable override).
     */
    private static int signatureArity(String signature) {
        int close = signature.indexOf(':');
        if (!signature.startsWith("<") || close < 0) return -1;
        String params = signature.substring(1, close);
        if (params.indexOf('+') >= 0) return -1;
        int count = 0;
        for (int i = 0; i < params.length(); i++) {
            char c = params.charAt(i);
            if (c == '<') {                            // a parametrised type: a<s>, f<n:n>
                int depth = 1;
                while (++i < params.length() && depth > 0) {
                    if (params.charAt(i) == '<') depth++;
                    else if (params.charAt(i) == '>') depth--;
                }
                continue;                              // already counted by its base symbol
            }
            if (c == '(') {                            // a union type: (sao)
                while (i < params.length() && params.charAt(i) != ')') i++;
                count++;
            } else if (c != '?' && c != '-') {
                count++;
            }
        }
        return count;
    }

    private EvaluatedView getEvaluatedViewInternal(String id, String viewId, ModelRuntime rt, JsonNode rawView) {
        ViewDefinition vd;
        try {
            vd = VIEW_MAPPER.treeToValue(rawView, ViewDefinition.class);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid viewDefinition in model " + id + ": " + e.getMessage(), e);
        }
        ViewSpec view = viewId == null ? findDefaultView(vd, id) : findView(vd, viewId, id);
        return ViewEvaluator.evaluate(
                id, view, rt.fullState(), rt.stateView().metaCache(),
                rt.expressionCache(), rt.model().constantsNode(),
                rt.model().libraryFunctions(), rt.model().libraryConstants());
    }

    /**
     * Evaluates the given view and returns only the components (flat, across the whole tree)
     * whose {@code bind} path is in the supplied set of changed paths.
     * Returns an empty map when the model has no view definition or the view is not found.
     */
    public Map<String, EvaluatedComponent> getViewDelta(
            String id, String viewId, Set<String> changedPaths) {
        ModelRuntime rt = requireRuntime(id);
        JsonNode rawView = rt.model().spec().viewDefinition();
        if (rawView == null || rawView.isNull()) return Map.of();
        ViewDefinition vd;
        try {
            vd = VIEW_MAPPER.treeToValue(rawView, ViewDefinition.class);
        } catch (Exception e) {
            return Map.of();
        }
        ViewSpec view;
        try {
            view = viewId == null ? findDefaultView(vd, id) : findView(vd, viewId, id);
        } catch (ModelNotFoundException e) {
            return Map.of();
        }
        EvaluatedView evaluated = ViewEvaluator.evaluate(
                id, view, rt.fullState(), rt.stateView().metaCache(),
                rt.expressionCache(), rt.model().constantsNode(),
                rt.model().libraryFunctions(), rt.model().libraryConstants());
        Map<String, EvaluatedComponent> delta = new HashMap<>();
        flatComponents(evaluated.components())
                .filter(c -> c.bind() != null && changedPaths.contains(c.bind()))
                .forEach(c -> delta.put(c.id(), c));
        return delta.isEmpty() ? Map.of() : Map.copyOf(delta);
    }

    private static Stream<EvaluatedComponent> flatComponents(List<EvaluatedComponent> components) {
        if (components == null) return Stream.empty();
        return components.stream().flatMap(c ->
                Stream.concat(Stream.of(c), flatComponents(c.components())));
    }

    private static ViewSpec findDefaultView(ViewDefinition vd, String modelId) {
        if (vd.views().isEmpty()) throw new ModelNotFoundException(modelId + " viewDefinition has no views");
        String defaultId = vd.defaultView();
        if (defaultId != null) {
            return vd.views().stream()
                    .filter(v -> defaultId.equals(v.id()))
                    .findFirst()
                    .orElse(vd.views().getFirst());
        }
        return vd.views().getFirst();
    }

    private static ViewSpec findView(ViewDefinition vd, String viewId, String modelId) {
        return vd.views().stream()
                .filter(v -> viewId.equals(v.id()))
                .findFirst()
                .orElseThrow(() -> new ModelNotFoundException(modelId + "/view/" + viewId));
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    /** @throws ModelNotFoundException if the model does not exist */
    public void deleteModel(String id) {
        deleteModel(id, null);
    }

    /** As {@link #deleteModel(String, String, DeleteOptions)} with {@link DeleteOptions#DEFAULT} (audit kept). */
    public void deleteModel(String id, String actor) {
        deleteModel(id, actor, DeleteOptions.DEFAULT);
    }

    /**
     * Deletes a model. The authorization decision (source {@code delete}, no paths), the removal of the persisted
     * spec/state ({@link SpecPersister#delete}) and the removal from the registry all happen under the model's
     * own lock, in that order, so no write can interleave and nothing is persisted or audited after the delete:
     * a mutation, fold-back or timer that was waiting for the lock is rejected with
     * {@link ModelNotFoundException}. The id's lifecycle lock is held throughout (listeners included), so a
     * same-id create waits and can never have its spec or audit wiped by this delete.
     *
     * <p>Every route removes the live model and its persisted spec/state; the audit trail is removed only when
     * {@code options.deleteAudit()} (the REST route). Delete listeners receive the options.
     *
     * @throws ModelNotFoundException       if the model does not exist
     * @throws AuthorizationDeniedException if the hook refuses (nothing removed)
     * @throws ModelDeleteFailedException   if the persisted data could not be removed (model kept; retry)
     */
    public void deleteModel(String id, String actor, DeleteOptions options) {
        DeleteOptions opts = options == null ? DeleteOptions.DEFAULT : options;
        var life = lifecycleLock(id);
        life.lock();
        try {
            ModelRuntime rt = requireRuntime(id);
            synchronized (rt) {
                assertLive(id, rt);
                authorizeUnderLock(id, actor, WriteSources.DELETE, Map.of());
                SpecPersister p = specPersister;
                if (p != null) {
                    // BEFORE the registry removal: while the id is still taken no same-id create can persist
                    // its own spec/baseline that this delete would then wipe.
                    try { p.delete(id); }
                    catch (RuntimeException e) {
                        log.error("Persisted data of model '{}' could not be removed; delete aborted, model kept: {}",
                                id, e.toString());
                        throw new ModelDeleteFailedException(id, e);
                    }
                }
                if (!registry.remove(id, rt)) throw new ModelNotFoundException(id, "deleted");
                mutationQueues.invalidate(id);
            }
            // Release the runtime's per-instance compiled-expression references so their classes become
            // reclaimable (a no-op for a server model that borrows the shared server-lifetime cache).
            rt.dispose();
            if (registry.contains(id)) {
                log.warn("Model '{}' was re-registered outside createModel during its delete; listeners skipped", id);
                return;
            }
            fireDeleted(id, opts);
        } finally {
            life.unlock();
        }
    }

    // ── Blob ──────────────────────────────────────────────────────────────────

    public BlobRef uploadBlob(InputStream data, String mediaType) throws IOException {
        return blobStore.store(data, mediaType);
    }

    /**
     * @throws NoSuchBlobException if no blob with that id exists
     */
    public InputStream downloadBlob(String blobId) throws IOException {
        if (!blobStore.exists(blobId)) throw new NoSuchBlobException(blobId);
        return blobStore.load(blobId);
    }

    /**
     * Returns a blob only if it is referenced by the named model's current state.
     *
     * @throws ModelNotFoundException      if the model does not exist
     * @throws BlobNotReferencedException  if the blob is not referenced by the model
     * @throws NoSuchBlobException         if the blob id is not in the store
     */
    public InputStream getBlobForModel(String modelId, String blobId) throws IOException {
        ModelRuntime rt = requireRuntime(modelId);
        if (!rt.stateView().containsBlob(blobId)) {
            throw new BlobNotReferencedException(modelId, blobId);
        }
        if (!blobStore.exists(blobId)) throw new NoSuchBlobException(blobId);
        return blobStore.load(blobId);
    }

    /**
     * Returns the set of blob ids referenced by any registered model — the "mark" set for blob
     * garbage collection (audit MEM-6). Includes each model's current state <b>and</b> its retained
     * history snapshots, so a blob reachable only through a point-in-time ({@code ?at=}) or
     * restore-from-history read is not swept as an orphan. Each runtime is read under its own lock so
     * the walk does not race a concurrent mutation.
     */
    public Set<String> referencedBlobIds() {
        Set<String> ids = new java.util.HashSet<>();
        for (String id : registry.allIds()) {
            ModelRuntime rt = registry.find(id).orElse(null);
            if (rt == null) continue;
            synchronized (rt) {
                rt.collectReferencedBlobIds(ids);
            }
        }
        return ids;
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    public ModelRegistry registry() { return registry; }

    /** Returns the number of available mutation slots for the given model (for monitoring/testing). */
    public int availableMutationSlots(String modelId) {
        Semaphore sem = mutationQueues.getIfPresent(modelId);
        return sem == null ? mutationQueueCapacity : sem.availablePermits();
    }

    private void acquireMutationSlot(String modelId) {
        // Use get() with loader so an expired entry is transparently recreated.
        // requireRuntime() already guards against genuinely absent models.
        Semaphore sem = mutationQueues.get(modelId, k -> new Semaphore(mutationQueueCapacity, true));
        if (!sem.tryAcquire()) throw new MutationQueueFullException(modelId, mutationQueueCapacity);
    }

    private void releaseMutationSlot(String modelId) {
        Semaphore sem = mutationQueues.getIfPresent(modelId);
        if (sem != null) sem.release();
    }

    private ModelRuntime requireRuntime(String id) {
        return registry.find(id)
                .orElseThrow(() -> new ModelNotFoundException(id));
    }

    /** Returns the subset of {@code backfill} whose paths are currently absent/null in {@code rt}. */
    private static Map<String, JsonNode> missingBackfill(ModelRuntime rt, Map<String, JsonNode> backfill) {
        if (backfill == null || backfill.isEmpty()) return Map.of();
        Map<String, JsonNode> missing = new HashMap<>();
        for (Map.Entry<String, JsonNode> e : backfill.entrySet()) {
            JsonNode current = rt.getValue(e.getKey());
            if (current == null || current.isMissingNode() || current.isNull()) {
                missing.put(e.getKey(), e.getValue());
            }
        }
        return missing;
    }
}
