package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.engine.ConstraintEvaluator;
import org.json_kula.valem.core.engine.DerivationTrace;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.model.BlobRef;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The set of model operations both CLI dispatchers ({@code ToolRegistry} for MCP,
 * {@code CommandDispatcher} for the console) invoke — the seam that lets each CLI run
 * <b>embedded</b> (the default {@link ModelService}, in-process, in-memory) or against a
 * <b>remote</b> {@code valem-web} server (a {@code RemoteModelOperations} backed by the
 * Java SDK) without either dispatcher knowing which.
 *
 * <p>This interface deliberately covers <i>only</i> the operations that map onto a running
 * model/server. Pure authoring/verification tools ({@code validate_spec}, {@code eval_expression},
 * {@code test_spec}, {@code dry_run} and the console equivalents) are pure functions of their
 * inputs and stay local in both modes, so they are not part of this facade.
 *
 * <p>Behaviour differs between modes only in lifetime, {@code listModels}
 * scope, {@code createModel} collisions, auth, and latency. Every method's contract — including the
 * domain exceptions thrown by {@link ModelService} — is otherwise identical across modes; a remote
 * implementation maps the equivalent HTTP failures (404/409/422/429) onto the same domain
 * exceptions so a caller cannot tell the modes apart by error shape.
 */
public interface ModelOperations {

    // ── Create ────────────────────────────────────────────────────────────────

    /** @see ModelService#createModel(ModelSpec) */
    void createModel(ModelSpec spec);

    // ── Mutation ────────────────────────────────────────────────────────────────

    /** @see ModelService#mutate(String, Map) */
    ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations);

    /** @see ModelService#patchMutate(String, JsonNode) */
    ModelService.MutationOutcome patchMutate(String id, JsonNode patchDoc);

    /**
     * As {@link #mutate(String, Map)}, attributing the write to an opaque {@code actor}. The default
     * accepts only a null/blank actor and otherwise refuses, so an implementation that cannot carry the
     * actor never silently drops it.
     *
     * @see ModelService#mutate(String, Map, String)
     */
    default ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor) {
        requireNoActor(actor);
        return mutate(id, mutations);
    }

    /** @see ModelService#patchMutate(String, JsonNode, String) */
    default ModelService.MutationOutcome patchMutate(String id, JsonNode patchDoc, String actor) {
        requireNoActor(actor);
        return patchMutate(id, patchDoc);
    }

    /**
     * As {@link #mutate(String, Map, String)} for an in-process engine write that names its own
     * {@linkplain WriteSources source}. Only {@link ModelService} can honour it; any other implementation
     * (a remote server, reached over HTTP) cannot declare an engine source, and the default applies the write
     * as an ordinary no-actor client write, which is what the remote server will see.
     *
     * @see ModelService#mutate(String, Map, String, String)
     */
    default ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor, String source) {
        return actor == null ? mutate(id, mutations) : mutate(id, mutations, actor);
    }

    /** @see ModelService#createModel(ModelSpec, String) */
    default void createModel(ModelSpec spec, String actor) {
        requireNoActor(actor);
        createModel(spec);
    }

    /** @see ModelService#restore(String, Snapshot, String) */
    default void restore(String id, Snapshot snapshot, String actor) {
        requireNoActor(actor);
        restore(id, snapshot);
    }

    /** @see ModelService#evolveSpec(String, SpecEvolution, String) */
    default ModelSpec evolveSpec(String id, SpecEvolution evolution, String actor) {
        requireNoActor(actor);
        return evolveSpec(id, evolution);
    }

    /** @see ModelService#deleteModel(String, String) */
    default void deleteModel(String id, String actor) {
        requireNoActor(actor);
        deleteModel(id);
    }

    /**
     * As {@link #deleteModel(String, String)} with explicit {@link DeleteOptions}. Only {@link ModelService}
     * honours the options (a remote server decides for itself); the default ignores them.
     *
     * @see ModelService#deleteModel(String, String, DeleteOptions)
     */
    default void deleteModel(String id, String actor, DeleteOptions options) {
        deleteModel(id, actor);
    }

    /**
     * Asks the authorization hook in force whether a write WOULD be allowed. Nothing is written or audited. Only
     * {@link ModelService} knows its hook; the default throws, so a caller never reports a guess.
     *
     * @see ModelService#previewAuthorization(String, String, String, Map, String)
     */
    default AuthorizationDecision previewAuthorization(String id, String actor, String source,
                                                       Map<String, JsonNode> values, String effectId) {
        throw new UnsupportedOperationException("this ModelOperations cannot preview an authorization decision");
    }

    private static void requireNoActor(String actor) {
        if (actor != null && !actor.isBlank()) {
            throw new UnsupportedOperationException("this ModelOperations cannot carry an actor");
        }
    }

    // ── Read ────────────────────────────────────────────────────────────────────

    /** @see ModelService#listModels() */
    List<String> listModels();

    /** @see ModelService#getSpec(String) */
    ModelSpec getSpec(String id);

    /** @see ModelService#getInfo(String) */
    ModelInfo getInfo(String id);

    /** @see ModelService#getState(String, Instant) */
    ObjectNode getState(String id, Instant at);

    /** @see ModelService#getFieldValue(String, String) */
    JsonNode getFieldValue(String id, String path);

    /** @see ModelService#getHistory(String) */
    List<String> getHistory(String id);

    /** @see ModelService#getEffectiveSchema(String, String) */
    ObjectNode getEffectiveSchema(String id, String path);

    /** @see ModelService#explain(String, String) */
    List<DerivationTrace> explain(String id, String path);

    /** @see ModelService#graph(String) */
    org.json_kula.valem.core.graph.ModelGraph graph(String id);

    /**
     * Every {@code flag} rule that fails on the model's current state. A mutation result reports only
     * the rules its own cycle re-evaluated, so a view opened later needs this to show the rest.
     * A facade that cannot ask (a remote server has no such endpoint) answers an empty list.
     *
     * @see ModelService#currentFlags(String)
     */
    default List<ConstraintEvaluator.Violation> currentFlags(String id) {
        return List.of();
    }

    /** @see ModelService#getAudit(String, String, Instant, Instant, int) */
    JsonNode getAudit(String id, String pathPrefix, Instant from, Instant to, int limit);

    /** @see ModelService#verifyAudit(String) */
    JsonNode verifyAudit(String id);

    // ── Snapshot ──────────────────────────────────────────────────────────────

    /** @see ModelService#snapshot(String) */
    Snapshot snapshot(String id);

    /** @see ModelService#restore(String, Snapshot) */
    void restore(String id, Snapshot snapshot);

    // ── Spec evolution ────────────────────────────────────────────────────────

    /** @see ModelService#evolveSpec(String, SpecEvolution) */
    ModelSpec evolveSpec(String id, SpecEvolution evolution);

    // ── View ──────────────────────────────────────────────────────────────────

    /**
     * The evaluated view as a renderer-agnostic JSON tree (the same shape {@code GET /models/{id}/view}
     * serves). Returned as {@link JsonNode} rather than the typed {@code EvaluatedView} because the
     * evaluated component tree is a sealed hierarchy with no deserialization type info — the facade
     * carries the already-resolved tree so a remote implementation can pass the server's response
     * through unchanged. Embedded mode serialises its {@code EvaluatedView} to the identical tree.
     *
     * @see ModelService#getView(String, String)
     */
    JsonNode getView(String id, String viewId);

    /**
     * The model's library vocabulary: what it exports, of what kind, with what signature and arity,
     * and which layer each export came from. {@code null} when the model declares no library.
     *
     * <p>Exists so tooling — editor autocomplete, an agent about to write an expression — can ask
     * "what may I call here" without re-deriving it from the definition text.
     *
     * @see ModelService#getLibrary(String)
     */
    JsonNode getLibrary(String id);

    // ── Delete ────────────────────────────────────────────────────────────────

    /** @see ModelService#deleteModel(String) */
    void deleteModel(String id);

    // ── Blob ──────────────────────────────────────────────────────────────────

    /** @see ModelService#uploadBlob(InputStream, String) */
    BlobRef uploadBlob(InputStream data, String mediaType) throws IOException;

    /** @see ModelService#downloadBlob(String) */
    InputStream downloadBlob(String blobId) throws IOException;

    /** @see ModelService#getBlobForModel(String, String) */
    InputStream getBlobForModel(String modelId, String blobId) throws IOException;
}
