package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json_kula.valem.api.reference.LocalModelRepository;
import org.json_kula.valem.api.reference.ModelResolver;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.engine.spi.EffectKindRegistry;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.service.AuthorizationDecision;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.json_kula.valem.service.WriteRequest;
import org.json_kula.valem.service.WriteSources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Engine-originated writes are told apart from client writes: effect bookkeeping is {@code effect-status},
 * a link write into another model is {@code link} with the originating model, and a fold-back the policy
 * refuses ends in the terminal phase {@code denied} instead of being re-driven forever.
 */
class EngineWriteSourcesTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private ModelService service;
    private final List<WriteRequest> seen = new CopyOnWriteArrayList<>();

    @BeforeEach
    void wire() {
        EffectKindRegistry.configure(List.of());
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        EffectMetrics metrics = new EffectMetrics(new SimpleMeterRegistry());
        HttpEffectExecutor http = new HttpEffectExecutor(service, new EgressGuard(false, 1_048_576), metrics);
        ModelResolver resolver = new ModelResolver(List.of(new LocalModelRepository(service)));
        LinkEffectExecutor link = new LinkEffectExecutor(service, resolver, metrics);
        LlmEffectExecutor llm = new LlmEffectExecutor(service, null, metrics);
        TimerEffectExecutor timer = new TimerEffectExecutor(service, metrics);
        var approvals = new org.json_kula.valem.api.authz.EffectApprovalRegistry(
                org.json_kula.valem.api.authz.EffectApprovalRegistry.Mode.APPROVE, service);
        service.setEffectExecutor(new CompositeEffectExecutor(http, link, llm, timer, approvals, service));
    }

    private static final String AGG = """
            { "id": "agg", "version": "1.0.0", "schema": {},
              "derivations": [ {"path": "$.total", "expr": "$sum(children.*.subtotal)"} ] }
            """;

    private static final String LEAF = """
            { "id": "leaf", "version": "1.0.0", "schema": {},
              "effects": [ {
                "id": "push", "executor": "server",
                "trigger": "subtotal >= 0", "dedupeKey": "subtotal",
                "target": { "ref": "agg", "path": "$.children.a.subtotal" },
                "body": "subtotal",
                "response": { "set": { "$.io.ackTotal": "$response.total" } },
                "statusPath": "$.io.push"
              } ] }
            """;

    private void setUpModels() throws Exception {
        service.createModel(mapper.readValue(AGG, ModelSpec.class));
        service.createModel(mapper.readValue(LEAF, ModelSpec.class));
    }

    private static void await(BooleanSupplier c) throws InterruptedException {
        long end = System.currentTimeMillis() + 10_000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("condition not reached in 10s");
            Thread.sleep(25);
        }
    }

    private String phase() {
        return service.getState("leaf", null).path("io").path("push").path("phase").asText("");
    }

    @Test
    void a_whole_link_chain_runs_under_a_policy_that_denies_client_writes_and_each_write_has_its_own_source()
            throws Exception {
        setUpModels();
        service.setAuthorizationHook(r -> {
            seen.add(r);
            return WriteSources.CLIENT.equals(r.source())
                    ? AuthorizationDecision.deny("clients-denied", "no client writes")
                    : AuthorizationDecision.allow();
        });

        // The kick-off is not a client write here (a card write), so the policy admits it.
        service.mutate("leaf", Map.of("$.subtotal", IntNode.valueOf(100)), null, WriteSources.CARD);
        await(() -> "applied".equals(phase()));

        assertThat(service.getState("agg", null).path("total").asInt()).isEqualTo(100);
        assertThat(seen).noneMatch(r -> WriteSources.CLIENT.equals(r.source()));

        // Bookkeeping on the leaf: effect-status, no actor.
        assertThat(seen).anyMatch(r -> r.modelId().equals("leaf") && r.source().equals("effect-status")
                && r.actor() == null && r.paths().contains("$.io.push.phase"));
        // The write into the other model: link, with the originating model.
        assertThat(seen).anyMatch(r -> r.modelId().equals("agg") && r.source().equals("link")
                && "leaf".equals(r.origin()) && r.actor() == null);
        // The result folded back: foldback.
        assertThat(seen).anyMatch(r -> r.modelId().equals("leaf") && r.source().equals("foldback"));
    }

    @Test
    void a_denied_foldback_ends_in_the_terminal_phase_denied_and_reconcile_does_not_redrive_it() throws Exception {
        setUpModels();
        service.setAuthorizationHook(r -> WriteSources.FOLDBACK.equals(r.source())
                ? AuthorizationDecision.deny("no-foldback", "fold-backs are refused")
                : AuthorizationDecision.allow());

        service.mutate("leaf", Map.of("$.subtotal", IntNode.valueOf(100)), null, WriteSources.CARD);
        await(() -> "denied".equals(phase()));

        var status = service.getState("leaf", null).path("io").path("push");
        assertThat(status.path("error").asText()).startsWith("no-foldback");
        assertThat(service.getState("leaf", null).path("io").has("ackTotal")).isFalse();   // the result was not applied

        assertThat(service.reconcileEffects("leaf")).as("denied is terminal: reconcile must not re-fire").isZero();
        Thread.sleep(300);
        assertThat(phase()).isEqualTo("denied");
    }
}
