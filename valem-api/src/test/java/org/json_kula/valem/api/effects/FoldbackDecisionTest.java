package org.json_kula.valem.api.effects;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.engine.EffectDispatcher.FoldbackDecision;
import org.json_kula.valem.core.engine.spi.EffectKindRegistry;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code EffectShell.applyFoldback} returns the decision it took: CURRENT, SUPERSEDED or CANCELLED. */
class FoldbackDecisionTest {

    static final String HOST = """
        {"id":"h","version":"1.0.0",
         "schema":{"type":"object","properties":{"go":{"type":"boolean"},"x":{"type":["number","null"]}}},
         "effects":[{"id":"mk","executor":"provision","trigger":"go = true and x != null","dedupeKey":"x",
            "statusPath":"$.io",
            "config":{"childSpec":{"version":"1.0.0",
               "schema":{"type":"object","properties":{"n":{"type":["number","null"]}}}}}}]}
        """;

    private final ObjectMapper om = new ObjectMapper();
    private ModelService service;
    private ProvisionTestExecutor exec;

    @BeforeEach
    void setUp() throws Exception {
        EffectKindRegistry.configure(List.of());
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        exec = new ProvisionTestExecutor(service, new EffectMetrics(new SimpleMeterRegistry()));
        service.setEffectExecutor(new CompositeEffectExecutor(
                null, null, null, null,
                new org.json_kula.valem.api.authz.EffectApprovalRegistry(
                        org.json_kula.valem.api.authz.EffectApprovalRegistry.Mode.APPROVE, service),
                service, List.of(exec)));
        service.createModel(om.readValue(HOST, ModelSpec.class));
    }

    private void fire(String x) throws Exception {
        service.mutate("h", Map.of("$.go", om.readTree("true"), "$.x", om.readTree(x)));
    }

    @Test
    void currentWhenNothingChangedInFlight() throws Exception {
        fire("1");
        assertThat(RestartRig.waitFor(() -> !exec.decisions.isEmpty(), 5000)).isTrue();
        assertThat(exec.decisions).containsExactly(FoldbackDecision.CURRENT);
        assertThat(service.getState("h", null).path("io").path("phase").asText()).isEqualTo("applied");
    }

    @Test
    void supersededWhenTheKeyChangedInFlight() throws Exception {
        exec.gate = new CountDownLatch(1);
        exec.started = new CountDownLatch(1);
        fire("1");
        assertThat(exec.started.await(5, TimeUnit.SECONDS)).isTrue();
        // wait for the in-flight marker so the guard is up before the state changes
        assertThat(RestartRig.waitFor(() -> "in_flight".equals(
                service.getState("h", null).path("io").path("phase").asText()), 5000)).isTrue();
        service.mutate("h", Map.of("$.x", om.readTree("2")));     // newer input while the first is in flight
        exec.gate.countDown();
        // the stale result is discarded (SUPERSEDED) and the trailing fire for the new key completes (CURRENT);
        // the two run on different threads, so their recording order is not deterministic
        assertThat(RestartRig.waitFor(() -> exec.decisions.size() >= 2, 5000)).isTrue();
        assertThat(exec.decisions).containsExactlyInAnyOrder(FoldbackDecision.SUPERSEDED, FoldbackDecision.CURRENT);
    }

    @Test
    void cancelledWhenTheTriggerNoLongerHolds() throws Exception {
        exec.gate = new CountDownLatch(1);
        exec.started = new CountDownLatch(1);
        fire("1");
        assertThat(exec.started.await(5, TimeUnit.SECONDS)).isTrue();
        // wait for the in-flight marker so the guard is up before the state changes
        assertThat(RestartRig.waitFor(() -> "in_flight".equals(
                service.getState("h", null).path("io").path("phase").asText()), 5000)).isTrue();
        service.mutate("h", Map.of("$.go", om.readTree("false")));
        exec.gate.countDown();
        assertThat(RestartRig.waitFor(() -> !exec.decisions.isEmpty(), 5000)).isTrue();
        assertThat(exec.decisions).containsExactly(FoldbackDecision.CANCELLED);
        assertThat(service.getState("h", null).path("io").path("phase").asText()).isEqualTo("cancelled");
    }
}
