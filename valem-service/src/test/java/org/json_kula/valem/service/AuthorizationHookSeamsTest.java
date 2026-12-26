package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.engine.ModelRuntime;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.model.ModelSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Review fixes for the identity seam: source vocabulary, origin, delete, spec change, leaf paths, sinks. */
class AuthorizationHookSeamsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SPEC = """
            {
              "id": "m1", "version": "1.0.0",
              "schema": {},
              "derivations": [ {"path": "$.total", "expr": "sub + tax"} ],
              "constraints": [ {"id": "cap", "expr": "total <= 100", "policy": "rollback"} ]
            }
            """;

    private ModelService service;
    private final List<String> audited = new CopyOnWriteArrayList<>();

    private static ModelService.AuditSink recordingSink(List<String> out) {
        return new ModelService.AuditSink() {
            @Override public void record(String m, String v, String source, Map<String, JsonNode> mu,
                                         ModelRuntime.MutationResult r, Instant at) { out.add(source + ":null"); }
            @Override public void record(String m, String v, String source, String actor, Map<String, JsonNode> mu,
                                         ModelRuntime.MutationResult r, Instant at) { out.add(source + ":" + actor); }
        };
    }

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        service.setAuditSink(recordingSink(audited));
        service.createModel(MAPPER.readValue(SPEC, ModelSpec.class));
        service.mutate("m1", Map.of("$.sub", NF.numberNode(10), "$.tax", NF.numberNode(1)));
        audited.clear();
    }

    // ── item 1: engine writes have their own source ─────────────────────────────

    @Test
    void engine_bookkeeping_sources_pass_a_policy_that_denies_client_writes() {
        List<WriteRequest> seen = new ArrayList<>();
        service.setAuthorizationHook(r -> {
            seen.add(r);
            return WriteSources.CLIENT.equals(r.source())
                    ? AuthorizationDecision.deny("clients-denied", "no client writes")
                    : AuthorizationDecision.allow();
        });

        assertThatThrownBy(() -> service.mutate("m1", Map.of("$.sub", NF.numberNode(20)), "mallory"))
                .isInstanceOf(AuthorizationDeniedException.class);

        service.mutate("m1", Map.of("$.io.phase", NF.textNode("in_flight")), null, WriteSources.EFFECT_STATUS);
        service.mutate("m1", Map.of("$.sub", NF.numberNode(7)), null, WriteSources.WATCH);
        service.mutate("m1", Map.of("$.tax", NF.numberNode(2)), null, WriteSources.CARD);

        assertThat(service.getState("m1", null).path("io").path("phase").asText()).isEqualTo("in_flight");
        assertThat(seen).extracting(WriteRequest::source)
                .containsExactly("client", "effect-status", "watch", "card");
        assertThat(seen.get(1).actor()).isNull();
        assertThat(audited).containsExactly("effect-status:null", "watch:null", "card:null");
    }

    @Test
    void a_source_that_has_its_own_entry_point_cannot_be_claimed_through_mutate() {
        assertThatThrownBy(() -> service.mutate("m1", Map.of("$.sub", NF.numberNode(1)), null, "foldback"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.mutate("m1", Map.of("$.sub", NF.numberNode(1)), null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── item 2: origin ──────────────────────────────────────────────────────────

    @Test
    void a_link_write_carries_source_link_and_the_origin_model() {
        List<WriteRequest> seen = new ArrayList<>();
        service.setAuthorizationHook(r -> { seen.add(r); return AuthorizationDecision.allow(); });
        service.mutate("m1", Map.of("$.sub", NF.numberNode(3)), null, WriteSources.LINK, "source-model");
        service.mutate("m1", Map.of("$.sub", NF.numberNode(4)), "alice");

        assertThat(seen.get(0).source()).isEqualTo("link");
        assertThat(seen.get(0).origin()).isEqualTo("source-model");
        assertThat(seen.get(0).actor()).isNull();
        assertThat(seen.get(1).origin()).isNull();
    }

    // ── item 3: delete ──────────────────────────────────────────────────────────

    @Test
    void delete_is_asked_before_anything_is_removed_and_a_denial_removes_nothing() {
        List<Boolean> stillRegisteredAtHookTime = new ArrayList<>();
        List<WriteRequest> seen = new ArrayList<>();
        service.setAuthorizationHook(r -> {
            seen.add(r);
            stillRegisteredAtHookTime.add(service.listModels().contains("m1"));
            return AuthorizationDecision.deny("no-delete", "deleting is not allowed");
        });

        assertThatThrownBy(() -> service.deleteModel("m1", "mallory"))
                .isInstanceOfSatisfying(AuthorizationDeniedException.class,
                        e -> assertThat(e.reason().code()).isEqualTo("no-delete"));

        assertThat(service.listModels()).contains("m1");
        assertThat(service.getState("m1", null).path("sub").asInt()).isEqualTo(10);
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).source()).isEqualTo("delete");
        assertThat(seen.get(0).actor()).isEqualTo("mallory");
        assertThat(seen.get(0).paths()).isEmpty();
        assertThat(stillRegisteredAtHookTime).containsExactly(true);

        service.setAuthorizationHook(AuthorizationHook.ALLOW_ALL);
        service.deleteModel("m1", "alice");
        assertThat(service.listModels()).doesNotContain("m1");
    }

    @Test
    void deleting_a_missing_model_is_still_not_found() {
        assertThatThrownBy(() -> service.deleteModel("nope", "alice")).isInstanceOf(ModelNotFoundException.class);
    }

    // ── item 4: the spec change is visible ──────────────────────────────────────

    @Test
    void a_hook_can_deny_an_evolve_that_removes_a_constraint() throws Exception {
        service.setAuthorizationHook(r -> {
            if (!WriteSources.EVOLVE.equals(r.source())) return AuthorizationDecision.allow();
            boolean stripped = r.specChange().before().constraints().stream()
                    .anyMatch(c -> r.specChange().after().constraints().stream()
                            .noneMatch(n -> n.id().equals(c.id())));
            return stripped ? AuthorizationDecision.deny("constraint-removal", "constraints may not be removed")
                            : AuthorizationDecision.allow();
        });

        SpecEvolution strip = MAPPER.readValue(
                "{\"newVersion\":\"1.0.1\",\"removeConstraints\":[\"cap\"]}", SpecEvolution.class);
        assertThatThrownBy(() -> service.evolveSpec("m1", strip, "mallory"))
                .isInstanceOfSatisfying(AuthorizationDeniedException.class,
                        e -> assertThat(e.reason().code()).isEqualTo("constraint-removal"));
        assertThat(service.getSpec("m1").constraints()).hasSize(1);
        assertThat(service.getSpec("m1").version()).isEqualTo("1.0.0");

        // An evolve that keeps the constraint is allowed.
        service.evolveSpec("m1", MAPPER.readValue("{\"newVersion\":\"1.0.2\"}", SpecEvolution.class), "alice");
        assertThat(service.getSpec("m1").version()).isEqualTo("1.0.2");
    }

    @Test
    void init_shows_the_new_spec_and_no_before() throws Exception {
        List<WriteRequest> seen = new ArrayList<>();
        service.setAuthorizationHook(r -> { seen.add(r); return AuthorizationDecision.allow(); });
        service.createModel(MAPPER.readValue(SPEC.replace("\"m1\"", "\"m2\""), ModelSpec.class), "alice");
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).specChange().before()).isNull();
        assertThat(seen.get(0).specChange().after().id()).isEqualTo("m2");
    }

    // ── item 6: container and root writes cannot dodge a leaf-keyed policy ──────

    private void policyProtectingOrderStatus() {
        service.setAuthorizationHook(r -> r.touches("$.order.status")
                ? AuthorizationDecision.deny("status-locked", "order status is locked", "$.order.status")
                : AuthorizationDecision.allow());
    }

    @Test
    void writing_a_container_or_the_root_cannot_bypass_a_leaf_keyed_policy() throws Exception {
        policyProtectingOrderStatus();
        assertThatThrownBy(() -> service.mutate("m1", Map.of("$.order.status", NF.textNode("x")), "a"))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.mutate("m1",
                Map.of("$.order", MAPPER.readTree("{\"status\":\"x\"}")), "a"))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.mutate("m1",
                Map.of("$.order", MAPPER.readTree("{\"qty\":1}")), "a"))   // replaces the container: touches status
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.mutate("m1",
                Map.of("$", MAPPER.readTree("{\"order\":{\"status\":\"x\"},\"sub\":1,\"tax\":1}")), "a"))
                .isInstanceOf(AuthorizationDeniedException.class);

        // Unrelated writes are untouched by the policy.
        service.mutate("m1", Map.of("$.order.qty", NF.numberNode(2)), "a");
        service.mutate("m1", Map.of("$.other", MAPPER.readTree("{\"a\":{\"b\":1}}")), "a");
        assertThat(service.getState("m1", null).path("order").has("status")).isFalse();
    }

    @Test
    void array_parent_patch_ops_cannot_bypass_an_element_keyed_policy() throws Exception {
        service.mutate("m1", Map.of("$.items", MAPPER.readTree("[{\"status\":\"a\"},{\"status\":\"b\"}]")));
        service.setAuthorizationHook(r -> r.touches("$.items[1].status")
                ? AuthorizationDecision.deny("locked", "locked") : AuthorizationDecision.allow());

        for (String patch : List.of(
                "[{\"op\":\"remove\",\"path\":\"/items/1\"}]",
                "[{\"op\":\"remove\",\"path\":\"/items/0\"}]",                       // shifts element 1
                "[{\"op\":\"add\",\"path\":\"/items/0\",\"value\":{\"status\":\"n\"}}]",
                "[{\"op\":\"move\",\"from\":\"/items/1\",\"path\":\"/items/0\"}]",
                "[{\"op\":\"copy\",\"from\":\"/items/0\",\"path\":\"/items/1\"}]",
                "[{\"op\":\"replace\",\"path\":\"/items\",\"value\":[]}]")) {
            assertThatThrownBy(() -> service.patchMutate("m1", MAPPER.readTree(patch), "a"))
                    .as(patch).isInstanceOf(AuthorizationDeniedException.class);
        }
        assertThat(service.getState("m1", null).path("items")).hasSize(2);
    }

    // ── item 7: no silent actor drop ─────────────────────────────────────────────

    @Test
    void the_default_actor_carrying_record_throws_for_a_non_null_actor() {
        List<String> legacy = new ArrayList<>();
        ModelService.AuditSink old = (m, v, source, mu, r, at) -> legacy.add(source);

        old.record("m", "1", "client", null, Map.of(), null, Instant.now());   // no actor: delegates
        assertThat(legacy).containsExactly("client");
        assertThatThrownBy(() -> old.record("m", "1", "client", "alice", Map.of(), null, Instant.now()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(old.carriesActor()).isFalse();
        assertThat(recordingSink(new ArrayList<>()).carriesActor()).isTrue();
    }

    @Test
    void an_actor_write_through_a_sink_that_would_drop_the_actor_is_refused_before_it_commits() {
        List<String> legacy = new ArrayList<>();
        service.setAuditSink((m, v, source, mu, r, at) -> legacy.add(source));

        assertThatThrownBy(() -> service.mutate("m1", Map.of("$.sub", NF.numberNode(50)), "alice"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(service.getState("m1", null).path("sub").asInt()).isEqualTo(10);   // nothing committed

        service.mutate("m1", Map.of("$.sub", NF.numberNode(51)));                      // no actor: fine
        assertThat(legacy).containsExactly("client");
    }

    // ── m6: re-entrancy ──────────────────────────────────────────────────────────

    @Test
    void a_hook_calling_back_into_a_write_fails_closed() {
        service.setAuthorizationHook(r -> {
            service.mutate("m1", Map.of("$.tax", NF.numberNode(99)), null);   // re-entry
            return AuthorizationDecision.allow();
        });
        assertThatThrownBy(() -> service.mutate("m1", Map.of("$.sub", NF.numberNode(20)), "alice"))
                .isInstanceOfSatisfying(AuthorizationDeniedException.class,
                        e -> assertThat(e.reason().code()).isEqualTo(ModelService.HOOK_ERROR_CODE));
        assertThat(service.getState("m1", null).path("tax").asInt()).isEqualTo(1);
        assertThat(service.getState("m1", null).path("sub").asInt()).isEqualTo(10);

        // The guard is released afterwards.
        service.setAuthorizationHook(AuthorizationHook.ALLOW_ALL);
        service.mutate("m1", Map.of("$.sub", NF.numberNode(20)));
        assertThat(service.getState("m1", null).path("sub").asInt()).isEqualTo(20);
    }
}
