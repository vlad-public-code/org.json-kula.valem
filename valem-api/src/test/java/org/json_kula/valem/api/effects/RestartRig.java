package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json_kula.valem.api.authz.EffectApprovalRegistry;
import org.json_kula.valem.api.persistence.ModelStoreSpecPersister;
import org.json_kula.valem.api.registry.ModelLoader;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.persistence.filesystem.FilesystemModelStore;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Restart rig: a {@link ModelService} wired like {@code ModelController} wires it (mutation persister and the
 * shared {@link ModelStoreSpecPersister}) over a {@link FilesystemModelStore}. A "restart" is a second rig over
 * the same directory after {@link #kill()}ing the first one's timer scheduler. {@link #startupLoad()} runs the
 * real {@link ModelLoader}.
 */
final class RestartRig {
    final ObjectMapper mapper = new ObjectMapper();
    final ModelService service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
    final FilesystemModelStore store;
    final TimerEffectExecutor timer;

    RestartRig(Path dir, Function<ModelService, List<EffectExecutor>> pluginFactory) {
        store = new FilesystemModelStore(dir, mapper);
        EffectMetrics metrics = new EffectMetrics(new SimpleMeterRegistry());
        HttpEffectExecutor http = new HttpEffectExecutor(service, new EgressGuard(false, 1_048_576), metrics);
        LinkEffectExecutor link = new LinkEffectExecutor(service, null, metrics);
        LlmEffectExecutor llm = new LlmEffectExecutor(service, null, metrics);
        timer = new TimerEffectExecutor(service, metrics);
        var approvals = new EffectApprovalRegistry(EffectApprovalRegistry.Mode.APPROVE, service);
        List<EffectExecutor> plugins = pluginFactory != null ? pluginFactory.apply(service) : List.of();
        service.setEffectExecutor(new CompositeEffectExecutor(http, link, llm, timer, approvals, service, plugins));
        service.setMutationPersister((id, m, at) -> {
            try { store.applyMutationPatch(id, patch(m), at); } catch (IOException e) { throw new RuntimeException(e); }
        });
        service.setSpecPersister(new ModelStoreSpecPersister(store));
    }

    private ArrayNode patch(Map<String, JsonNode> mutations) {
        ArrayNode a = mapper.createArrayNode();
        for (var e : mutations.entrySet()) {
            ObjectNode op = mapper.createObjectNode();
            String p = e.getKey().startsWith("$.") ? e.getKey().substring(2) : e.getKey();
            String ptr = "/" + p.replace("~", "~0").replace("/", "~1").replace(".", "/");
            if (e.getValue() == null || e.getValue().isNull()) { op.put("op", "remove"); op.put("path", ptr); }
            else { op.put("op", "add"); op.put("path", ptr); op.set("value", e.getValue()); }
            a.add(op);
        }
        return a;
    }

    ModelSpec spec(String json) throws Exception { return mapper.readValue(json, ModelSpec.class); }

    void create(String json) throws Exception { service.createModel(spec(json)); }

    void startupLoad() { new ModelLoader(store, service).run(null); }

    /** Simulates process death: the timer scheduler stops, nothing else is flushed. */
    void kill() {
        timer.shutdown();
        // let an in-flight fold-back that already started finish writing, so the temp dir can be cleaned up
        try { Thread.sleep(400); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    JsonNode j(String s) { try { return mapper.readTree(s); } catch (Exception e) { throw new RuntimeException(e); } }

    /** The persisted base document, or null when no snapshot was ever saved. */
    JsonNode persistedBase(String id) throws Exception {
        return store.loadSnapshot(id).map(s -> (JsonNode) s.baseDoc()).orElse(null);
    }

    static boolean waitFor(java.util.function.BooleanSupplier c, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.getAsBoolean()) return true; Thread.sleep(25); }
        return c.getAsBoolean();
    }
}
