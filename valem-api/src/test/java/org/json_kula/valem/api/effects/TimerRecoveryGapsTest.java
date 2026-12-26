package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.engine.spi.EffectKindRegistry;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Timer recovery across a restart. Reproduces the two gaps seen in practice and checks the fixes:
 * (1) an effect whose persisted edge key is stale is re-driven by reconcile; (2) a model without a root
 * {@code $} default still has a baseline snapshot, so mutated state survives. Also: a healthy restart
 * does not double-fire.
 */
class TimerRecoveryGapsTest {

    @TempDir Path dir;

    @BeforeEach void kinds() { EffectKindRegistry.configure(List.of()); }

    static final String TICK = """
        {"id":"tick","version":"1.0.0",
         "schema":{"type":"object","properties":{"started":{"type":"boolean"},
            "clock":{"type":"object","properties":{"tick":{"type":"number"}}}}},
         "defaultValues":[{"path":"$","expr":"{'started':false,'clock':{'tick':0}}"}],
         "effects":[{"id":"t","executor":"timer","trigger":"started = true","dedupeKey":"clock.tick",
            "afterMs":"200","response":{"set":{"$.clock.tick":"clock.tick + 1"}},"statusPath":"$.clock.io"}]}
        """;

    /** Same model but with NO root `$` default (gap 2). */
    static final String TICK_UNSEEDED = TICK.replace("\"id\":\"tick\"", "\"id\":\"ns\"")
            .replaceAll("\"defaultValues\":\\[.*?\\}\\],", "");

    static final String DEADLINE = """
        {"id":"dl","version":"1.0.0",
         "schema":{"type":"object","properties":{"deadline":{"type":["number","null"]},"fired":{"type":"number"}}},
         "defaultValues":[{"path":"$","expr":"{'deadline':null,'fired':0}"}],
         "effects":[{"id":"d","executor":"timer","trigger":"deadline != null","dedupeKey":"deadline",
            "at":"deadline","response":{"set":{"$.fired":"fired + 1"}},"statusPath":"$.io"}]}
        """;

    private long persistedTick(RestartRig r, String id) {
        try {
            var b = r.persistedBase(id);
            return b == null ? -1 : b.path("clock").path("tick").asLong(-1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Test
    void gap1_staleDedupeKeyIsReDrivenOnRestart() throws Exception {
        RestartRig w = new RestartRig(dir, null);
        ModelSpec spec = w.spec(TICK);
        w.store.saveSpec("tick", spec);
        // fold-back committed (tick 6, phase applied, key 5) but the next in_flight marker was never written
        ObjectNode base = (ObjectNode) w.j("{\"started\":true,\"clock\":{\"tick\":6,"
                + "\"io\":{\"phase\":\"applied\",\"key\":5,\"at\":\"2026-01-01T00:00:00Z\"}}}");
        w.store.saveSnapshot("tick", new Snapshot("tick", "1.0.0", base, Map.of(), Map.of()));

        RestartRig r = new RestartRig(dir, null);
        r.startupLoad();
        try {
            assertThat(RestartRig.waitFor(() -> r.service.getState("tick", null)
                    .path("clock").path("tick").asLong() > 6, 3000))
                    .as("the dead chain must be re-driven").isTrue();
        } finally { r.kill(); }
    }

    @Test
    void gap1_controlInFlightStillRecovers() throws Exception {
        RestartRig w = new RestartRig(dir, null);
        w.store.saveSpec("tick", w.spec(TICK));
        ObjectNode base = (ObjectNode) w.j("{\"started\":true,\"clock\":{\"tick\":6,"
                + "\"io\":{\"phase\":\"in_flight\",\"key\":6,\"at\":\"2026-01-01T00:00:00Z\"}}}");
        w.store.saveSnapshot("tick", new Snapshot("tick", "1.0.0", base, Map.of(), Map.of()));
        RestartRig r = new RestartRig(dir, null);
        r.startupLoad();
        try {
            assertThat(RestartRig.waitFor(() -> r.service.getState("tick", null)
                    .path("clock").path("tick").asLong() > 6, 3000)).isTrue();
        } finally { r.kill(); }
    }

    @Test
    void gap2_unseededModelKeepsMutatedStateAcrossRestart() throws Exception {
        RestartRig n = new RestartRig(dir, null);
        n.create(TICK_UNSEEDED);
        n.service.mutate("ns", Map.of("$.started", n.j("false"), "$.clock.tick", n.j("42")));
        n.kill();

        assertThat(n.store.loadSnapshot("ns")).as("baseline snapshot saved at create").isPresent();

        RestartRig n2 = new RestartRig(dir, null);
        n2.startupLoad();
        try {
            assertThat(n2.service.listModels()).contains("ns");
            assertThat(n2.service.getState("ns", null).path("clock").path("tick").asInt()).isEqualTo(42);
        } finally { n2.kill(); }
    }

    @Test
    void healthyRestartDoesNotDoubleFire() throws Exception {
        RestartRig a = new RestartRig(dir, null);
        a.create(DEADLINE);
        long due = System.currentTimeMillis() + 300;
        a.service.mutate("dl", Map.of("$.deadline", a.j(Long.toString(due))));
        assertThat(RestartRig.waitFor(() -> a.service.getState("dl", null).path("fired").asInt() == 1, 5000)).isTrue();
        a.kill();

        // restart twice: the completed (applied, key == current deadline) timer must not fire again
        for (int i = 0; i < 2; i++) {
            RestartRig b = new RestartRig(dir, null);
            b.startupLoad();
            Thread.sleep(700);
            assertThat(b.service.getState("dl", null).path("fired").asInt()).as("restart " + (i + 1)).isEqualTo(1);
            b.kill();
        }
    }

    @Test
    void healthyMidWaitRestartContinuesWithoutSkippingOrRepeating() throws Exception {
        RestartRig a = new RestartRig(dir, null);
        a.create(TICK);
        a.service.mutate("tick", Map.of("$.started", a.j("true")));
        assertThat(RestartRig.waitFor(() -> persistedTick(a, "tick") >= 2, 5000)).isTrue();
        a.kill();
        long before = persistedTick(a, "tick");

        RestartRig b = new RestartRig(dir, null);
        b.startupLoad();
        try {
            assertThat(RestartRig.waitFor(() -> b.service.getState("tick", null)
                    .path("clock").path("tick").asLong() >= before + 2, 5000)).isTrue();
            // one tick per timer: the counter never jumps by more than one between observations
            long prev = b.service.getState("tick", null).path("clock").path("tick").asLong();
            for (int i = 0; i < 6; i++) {
                Thread.sleep(60);
                long now = b.service.getState("tick", null).path("clock").path("tick").asLong();
                assertThat(now - prev).isBetween(0L, 1L);
                prev = now;
            }
        } finally { b.kill(); }
    }

    /**
     * A healthy applied timer whose persisted key was re-read as a different numeric node type than the
     * freshly evaluated key (long vs double, int vs double) must not look stale and re-fire on restart.
     */
    @Test
    void numericKeyOfDifferentJsonTypeDoesNotReFireOnRestart() throws Exception {
        String[][] cases = { {"1700000000000", "1700000000000.0"}, {"5", "5.0"} };
        for (String[] c : cases) {
            java.nio.file.Path sub = java.nio.file.Files.createTempDirectory(dir, "k");
            RestartRig w = new RestartRig(sub, null);
            w.store.saveSpec("dl", w.spec(DEADLINE));
            ObjectNode base = (ObjectNode) w.j("{\"deadline\":" + c[0] + ",\"fired\":0,"
                    + "\"io\":{\"phase\":\"applied\",\"key\":" + c[1] + ",\"at\":\"2026-01-01T00:00:00Z\"}}");
            w.store.saveSnapshot("dl", new Snapshot("dl", "1.0.0", base, Map.of(), Map.of()));

            RestartRig r = new RestartRig(sub, null);
            r.startupLoad();
            try {
                Thread.sleep(700);
                assertThat(r.service.getState("dl", null).path("fired").asInt())
                        .as("stored key " + c[1] + " vs state " + c[0]).isEqualTo(0);
            } finally { r.kill(); }
        }
    }
}
