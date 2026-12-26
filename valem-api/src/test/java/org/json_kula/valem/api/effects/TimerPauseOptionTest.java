package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.api.authz.EffectApprovalRegistry;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** A timer of a model that was watched and then left alone: paused by default, firing with {@code pauseWhenUnwatched=false}. */
class TimerPauseOptionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SPEC = """
            { "id": "%s", "schema": {},
              "effects": [ { "id": "expire", "executor": "timer",
                "trigger": "quote.status = 'sent'", "dedupeKey": "quote.id", "afterMs": "300",
                "response": { "set": { "$.quote.status": "'expired'" } }, "statusPath": "$.quote.ioExpiry" } ] }
            """;

    /** Wires a service with a timer, simulates a WebSocket watcher that came and left, arms the timer and returns the status after the delay. */
    private String statusAfterDelay(boolean pauseWhenUnwatched, String id) throws Exception {
        ModelService service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        EffectMetrics metrics = new EffectMetrics(new SimpleMeterRegistry());
        TimerEffectExecutor timer = new TimerEffectExecutor(service, metrics, pauseWhenUnwatched);
        try {
            var approvals = new EffectApprovalRegistry(EffectApprovalRegistry.Mode.APPROVE, service);
            var http = new HttpEffectExecutor(service, new EgressGuard(false, 1_048_576), metrics);
            var link = new LinkEffectExecutor(service, new org.json_kula.valem.api.reference.ModelResolver(
                    java.util.List.of(new org.json_kula.valem.api.reference.LocalModelRepository(service))), metrics,
                    new org.json_kula.valem.api.reference.WatchManager(service));
            service.setEffectExecutor(new CompositeEffectExecutor(http, link, new LlmEffectExecutor(service, null, metrics), timer, approvals, service));
            service.createModel(MAPPER.readValue(SPEC.formatted(id), ModelSpec.class));
            timer.onFirstSubscriber(id);
            timer.onLastUnsubscribe(id);   // the watcher left: the model is unobserved from here on
            service.mutate(id, Map.of("$.quote.id", TextNode.valueOf("q1"), "$.quote.status", TextNode.valueOf("sent")));
            waitUntil(() -> "expired".equals(service.getFieldValue(id, "$.quote.status").asText()), 2500);
            return service.getFieldValue(id, "$.quote.status").asText();
        } finally {
            timer.shutdown();
        }
    }

    @Test
    void anUnwatchedModelsTimerIsPausedByDefault() throws Exception {
        assertThat(statusAfterDelay(true, "pause-default")).isEqualTo("sent");
    }

    @Test
    void withPauseWhenUnwatchedOffTheTimerFiresWithNoObserver() throws Exception {
        assertThat(statusAfterDelay(false, "pause-off")).isEqualTo("expired");
    }

    private static void waitUntil(BooleanSupplier cond, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end && !cond.getAsBoolean()) Thread.sleep(25);
    }
}
