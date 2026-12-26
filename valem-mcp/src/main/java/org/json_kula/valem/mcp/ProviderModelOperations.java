package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.engine.ConstraintEvaluator;
import org.json_kula.valem.core.engine.DerivationTrace;
import org.json_kula.valem.core.graph.ModelGraph;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.model.BlobRef;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.json_kula.valem.service.AuthorizationDecision;
import org.json_kula.valem.service.DeleteOptions;
import org.json_kula.valem.service.ModelInfo;
import org.json_kula.valem.service.ModelOperations;
import org.json_kula.valem.service.ModelService;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The only {@link ModelOperations} a {@link McpToolProvider} ever sees (through {@link McpToolContext#models()}).
 *
 * <p>It is a {@code final} forwarding facade over exactly the operations the built-in tools use: it is not a
 * {@link ModelService}, cannot be cast to one, cannot be subclassed and exposes no accessor to what it forwards
 * to. A provider therefore cannot reach {@code setAuthorizationHook}, {@code completeFoldback}, the
 * source/origin/effectId overload of {@code mutate}, the delete listeners or any persister - only the same
 * hook-, audit- and persistence-covered operations a client write goes through (always as source
 * {@code client}).
 *
 * <p><b>Read-only enforcement.</b> {@link ToolRegistry} marks the calling thread while it runs a handler of a tool
 * declared {@code readOnly}; every mutating method of this facade throws on such a thread, so a tool cannot
 * write while claiming it only reads. {@link #readOnlyView()} gives a facade that always refuses writes.
 *
 * <p>Providers are trusted code: a handler that hands work to another thread escapes the per-thread mark.
 */
final class ProviderModelOperations implements ModelOperations {

    /** Set by {@link ToolRegistry} for the duration of a readOnly provider tool's handler. */
    private static final ThreadLocal<Boolean> READ_ONLY_CALL = new ThreadLocal<>();

    private final ModelOperations target;
    private final boolean alwaysReadOnly;

    ProviderModelOperations(ModelOperations target) {
        this(target, false);
    }

    private ProviderModelOperations(ModelOperations target, boolean alwaysReadOnly) {
        this.target = java.util.Objects.requireNonNull(target, "models");
        this.alwaysReadOnly = alwaysReadOnly;
    }

    /** A facade over the same models whose mutating methods always throw. */
    ModelOperations readOnlyView() {
        return alwaysReadOnly ? this : new ProviderModelOperations(target, true);
    }

    /** Runs {@code body} with this thread marked as executing a readOnly tool. */
    static <T> T asReadOnlyCall(java.util.concurrent.Callable<T> body) throws Exception {
        Boolean previous = READ_ONLY_CALL.get();
        READ_ONLY_CALL.set(Boolean.TRUE);
        try {
            return body.call();
        } finally {
            if (previous == null) READ_ONLY_CALL.remove(); else READ_ONLY_CALL.set(previous);
        }
    }

    private void write(String operation) {
        if (alwaysReadOnly || Boolean.TRUE.equals(READ_ONLY_CALL.get())) {
            throw new UnsupportedOperationException("'" + operation
                    + "' is a write, but this tool is declared readOnly; declare it as a write tool to modify models");
        }
    }

    // ── writes ──────────────────────────────────────────────────────────────────

    @Override public void createModel(ModelSpec spec) { write("createModel"); target.createModel(spec); }

    @Override public void createModel(ModelSpec spec, String actor) { write("createModel"); target.createModel(spec, actor); }

    @Override public ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations) {
        write("mutate");
        return target.mutate(id, mutations);
    }

    @Override public ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor) {
        write("mutate");
        return target.mutate(id, mutations, actor);
    }

    @Override public ModelService.MutationOutcome patchMutate(String id, JsonNode patchDoc) {
        write("patchMutate");
        return target.patchMutate(id, patchDoc);
    }

    @Override public ModelService.MutationOutcome patchMutate(String id, JsonNode patchDoc, String actor) {
        write("patchMutate");
        return target.patchMutate(id, patchDoc, actor);
    }

    @Override public void restore(String id, Snapshot snapshot) { write("restore"); target.restore(id, snapshot); }

    @Override public void restore(String id, Snapshot snapshot, String actor) {
        write("restore");
        target.restore(id, snapshot, actor);
    }

    @Override public ModelSpec evolveSpec(String id, SpecEvolution evolution) {
        write("evolveSpec");
        return target.evolveSpec(id, evolution);
    }

    @Override public ModelSpec evolveSpec(String id, SpecEvolution evolution, String actor) {
        write("evolveSpec");
        return target.evolveSpec(id, evolution, actor);
    }

    @Override public void deleteModel(String id) { write("deleteModel"); target.deleteModel(id); }

    @Override public void deleteModel(String id, String actor) { write("deleteModel"); target.deleteModel(id, actor); }

    /** The options are not forwarded: a provider cannot ask for the audit trail to be deleted. */
    @Override public void deleteModel(String id, String actor, DeleteOptions options) {
        deleteModel(id, actor);
    }

    @Override public BlobRef uploadBlob(InputStream data, String mediaType) throws IOException {
        write("uploadBlob");
        return target.uploadBlob(data, mediaType);
    }

    // ── reads ───────────────────────────────────────────────────────────────────

    /** A question to the hook, not a write, so a readOnly tool may ask it. */
    @Override public AuthorizationDecision previewAuthorization(String id, String actor, String source,
                                                                Map<String, JsonNode> values, String effectId) {
        return target.previewAuthorization(id, actor, source, values, effectId);
    }

    @Override public List<String> listModels() { return target.listModels(); }
    @Override public ModelSpec getSpec(String id) { return target.getSpec(id); }
    @Override public ModelInfo getInfo(String id) { return target.getInfo(id); }
    @Override public ObjectNode getState(String id, Instant at) { return target.getState(id, at); }
    @Override public JsonNode getFieldValue(String id, String path) { return target.getFieldValue(id, path); }
    @Override public List<String> getHistory(String id) { return target.getHistory(id); }
    @Override public ObjectNode getEffectiveSchema(String id, String path) { return target.getEffectiveSchema(id, path); }
    @Override public List<DerivationTrace> explain(String id, String path) { return target.explain(id, path); }
    @Override public ModelGraph graph(String id) { return target.graph(id); }
    @Override public List<ConstraintEvaluator.Violation> currentFlags(String id) { return target.currentFlags(id); }
    @Override public JsonNode getAudit(String id, String pathPrefix, Instant from, Instant to, int limit) {
        return target.getAudit(id, pathPrefix, from, to, limit);
    }
    @Override public JsonNode verifyAudit(String id) { return target.verifyAudit(id); }
    @Override public Snapshot snapshot(String id) { return target.snapshot(id); }
    @Override public JsonNode getView(String id, String viewId) { return target.getView(id, viewId); }
    @Override public JsonNode getLibrary(String id) { return target.getLibrary(id); }
    @Override public InputStream downloadBlob(String blobId) throws IOException { return target.downloadBlob(blobId); }
    @Override public InputStream getBlobForModel(String modelId, String blobId) throws IOException {
        return target.getBlobForModel(modelId, blobId);
    }
}
