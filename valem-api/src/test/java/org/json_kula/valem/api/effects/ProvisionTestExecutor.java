package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.engine.EffectDispatcher;
import org.json_kula.valem.core.engine.EffectRequest;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.service.ModelAlreadyExistsException;
import org.json_kula.valem.service.ModelService;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Test-only shell for {@link ProvisionTestKind}: creates a child model from {@code config.childSpec}
 * through plain {@code service.createModel} (no persistence logic of its own), then folds back and
 * records the {@link EffectDispatcher.FoldbackDecision}. An optional gate holds the fold-back so a test can
 * change state while the effect is in flight.
 */
public final class ProvisionTestExecutor extends EffectShell implements EffectExecutor {
    public final List<EffectDispatcher.FoldbackDecision> decisions = new CopyOnWriteArrayList<>();
    public volatile CountDownLatch gate;          // when set, fold-back waits for it
    public volatile CountDownLatch started;       // counted down once the run has begun
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public ProvisionTestExecutor(ModelService service, EffectMetrics metrics) { super(service, metrics); }

    @Override public String kind() { return ProvisionTestKind.KIND; }

    @Override
    public void submit(String modelId, EffectRequest.Plugin p) {
        pool.submit(() -> run(modelId, p));
    }

    private void run(String hostId, EffectRequest.Plugin p) {
        try {
            CountDownLatch s = started;
            if (s != null) s.countDown();
            setPhase(hostId, p.statusPath(), p.dedupeKey(), "in_flight", null);
            JsonNode cfg = p.params().get("config");
            ObjectNode childSpec = ((ObjectNode) cfg.get("childSpec")).deepCopy();
            childSpec.put("id", hostId + "--" + p.effectId());
            try { service.createModel(mapper.treeToValue(childSpec, ModelSpec.class)); }
            catch (ModelAlreadyExistsException ignored) { /* idempotent */ }
            CountDownLatch g = gate;
            if (g != null) g.await();
            decisions.add(applyFoldback(hostId, p.effectId(), p.statusPath(), p.dedupeKey(), Map.of()));
        } catch (Exception e) {
            log.warn("provision failed: {}", e.toString());
            setPhase(hostId, p.statusPath(), p.dedupeKey(), "failed", e.getMessage());
        }
    }
}
