package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.engine.spi.EffectKindRegistry;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The ModelService spec-persist hook: invoked on create/evolve, and a plugin-created model survives restart. */
class SpecPersistHookTest {

    @TempDir Path dir;
    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach void enableKinds() { EffectKindRegistry.configure(List.of()); }

    static final String PLAIN = """
        {"id":"p","version":"1.0.0","schema":{"type":"object","properties":{"a":{"type":["number","null"]}}}}
        """;

    static final String HOST = """
        {"id":"h","version":"1.0.0",
         "schema":{"type":"object","properties":{"go":{"type":"boolean"}}},
         "effects":[{"id":"mk","executor":"provision","trigger":"go = true","dedupeKey":"go","statusPath":"$.io",
            "config":{"childSpec":{"version":"1.0.0",
               "schema":{"type":"object","properties":{"n":{"type":["number","null"]}}}}}}]}
        """;

    private ModelService newService() { return new ModelService(new ModelRegistry(), new InMemoryBlobStore()); }

    @Test
    void noHookByDefaultAndCreateStillWorks() throws Exception {
        ModelService svc = newService();
        svc.createModel(om.readValue(PLAIN, ModelSpec.class));
        assertThat(svc.listModels()).containsExactly("p");
    }

    @Test
    void hookSeesCreateWithBaselineAndEvolveWithout() throws Exception {
        ModelService svc = newService();
        List<String> calls = new ArrayList<>();
        List<Snapshot> baselines = new ArrayList<>();
        svc.setSpecPersister((id, spec, base) -> { calls.add(id + "@" + spec.version()); baselines.add(base); });
        svc.createModel(om.readValue(PLAIN, ModelSpec.class));
        assertThat(calls).containsExactly("p@1.0.0");
        assertThat(baselines.get(0)).isNotNull();

        svc.evolveSpec("p", om.readValue("{\"newVersion\":\"1.1.0\"}", SpecEvolution.class));
        assertThat(calls).containsExactly("p@1.0.0", "p@1.1.0");
        assertThat(baselines.get(1)).isNull();
    }

    @Test
    void failedCreateDoesNotInvokeHook() throws Exception {
        ModelService svc = newService();
        List<String> calls = new ArrayList<>();
        svc.setSpecPersister((id, spec, base) -> calls.add(id));
        ModelSpec spec = om.readValue(PLAIN, ModelSpec.class);
        svc.createModel(spec);
        assertThrows(RuntimeException.class, () -> svc.createModel(spec));   // duplicate id
        assertThat(calls).hasSize(1);
    }

    @Test
    void throwingHookDoesNotFailCreate() throws Exception {
        ModelService svc = newService();
        svc.setSpecPersister((id, spec, base) -> { throw new IllegalStateException("disk full"); });
        svc.createModel(om.readValue(PLAIN, ModelSpec.class));
        assertThat(svc.listModels()).containsExactly("p");
    }

    @Test
    void pluginCreatedChildSurvivesRestart() throws Exception {
        ProvisionTestExecutor[] exec = new ProvisionTestExecutor[1];
        RestartRig r1 = new RestartRig(dir, svc -> {
            exec[0] = new ProvisionTestExecutor(svc, new EffectMetrics(new SimpleMeterRegistry()));
            return List.of(exec[0]);
        });
        r1.create(HOST);
        r1.service.mutate("h", Map.of("$.go", r1.j("true")));
        assertThat(RestartRig.waitFor(() -> r1.service.listModels().contains("h--mk")
                && !exec[0].decisions.isEmpty(), 5000)).isTrue();
        r1.service.mutate("h--mk", Map.of("$.n", r1.j("7")));
        r1.kill();

        // the child's spec was persisted by the service hook; the executor has no persistence code
        assertThat(r1.store.loadSpec("h--mk")).isPresent();

        RestartRig r2 = new RestartRig(dir, null);
        r2.startupLoad();
        assertThat(r2.service.listModels()).contains("h", "h--mk");
        assertThat(r2.service.getState("h--mk", null).path("n").asInt()).isEqualTo(7);
        r2.kill();
    }
}
