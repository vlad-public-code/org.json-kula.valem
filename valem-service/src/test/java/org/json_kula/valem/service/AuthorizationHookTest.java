package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.engine.ConstraintEvaluator;
import org.json_kula.valem.core.engine.EffectDispatcher;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthorizationHookTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SPEC = """
            {
              "id": "authz", "version": "1.0.0",
              "schema": {},
              "derivations": [ {"path": "$.total", "expr": "sub + tax"} ],
              "constraints": [ {"id": "cap", "expr": "total <= 100", "policy": "rollback"} ],
              "effects": [ {"id": "e1", "executor": "caller", "trigger": "go = true", "emit": "ping"} ]
            }
            """;

    private ModelService service;
    private final List<WriteRequest> seen = new CopyOnWriteArrayList<>();
    private final List<String> audited = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        service.setAuditSink(new ModelService.AuditSink() {
            @Override public void record(String m, String v, String source, Map<String, JsonNode> mu,
                                         org.json_kula.valem.core.engine.ModelRuntime.MutationResult r,
                                         java.time.Instant at) { audited.add(source); }
            @Override public void record(String m, String v, String source, String actor,
                                         Map<String, JsonNode> mu,
                                         org.json_kula.valem.core.engine.ModelRuntime.MutationResult r,
                                         java.time.Instant at) { audited.add(source); }
        });
        service.createModel(MAPPER.readValue(SPEC, ModelSpec.class));
        service.mutate("authz", Map.of("$.sub", NF.numberNode(10), "$.tax", NF.numberNode(1)));
        audited.clear();
    }

    private AuthorizationHook recording(AuthorizationDecision answer) {
        return r -> { seen.add(r); return answer; };
    }

    private JsonNode total() {
        return service.getState("authz", null).path("total");
    }

    @Test
    void default_hook_allows_everything_and_actor_is_optional() {
        service.mutate("authz", Map.of("$.sub", NF.numberNode(20)));
        service.mutate("authz", Map.of("$.sub", NF.numberNode(30)), "alice");
        assertThat(total().asInt()).isEqualTo(31);
        assertThat(service.authorizationHook()).isSameAs(AuthorizationHook.ALLOW_ALL);
    }

    @Test
    void hook_sees_actor_source_canonical_paths_and_values_for_mutate() {
        service.setAuthorizationHook(recording(AuthorizationDecision.allow()));
        service.mutate("authz", Map.of("sub", NF.numberNode(20)), "alice");

        assertThat(seen).hasSize(1);
        WriteRequest r = seen.get(0);
        assertThat(r.modelId()).isEqualTo("authz");
        assertThat(r.actor()).isEqualTo("alice");
        assertThat(r.source()).isEqualTo("client");
        assertThat(r.paths()).containsExactly("$.sub");                       // canonicalised from "sub"
        assertThat(r.values().get("$.sub").asInt()).isEqualTo(20);
    }

    @Test
    void hook_sees_source_patch_with_the_paths_and_values_the_patch_writes() throws Exception {
        service.setAuthorizationHook(recording(AuthorizationDecision.allow()));
        service.patchMutate("authz", MAPPER.readTree(
                "[{\"op\":\"add\",\"path\":\"/sub\",\"value\":25}]"), "bob");

        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).source()).isEqualTo("patch");
        assertThat(seen.get(0).actor()).isEqualTo("bob");
        assertThat(seen.get(0).paths()).containsExactly("$.sub");
        assertThat(seen.get(0).values().get("$.sub").asInt()).isEqualTo(25);
    }

    @Test
    void a_denial_rolls_back_nothing_changes_and_nothing_is_audited() {
        service.setAuthorizationHook(recording(
                AuthorizationDecision.deny("not-approver", "only approvers may write this", "$.sub")));
        int before = total().asInt();

        assertThatThrownBy(() -> service.mutate("authz", Map.of("$.sub", NF.numberNode(50)), "mallory"))
                .isInstanceOfSatisfying(AuthorizationDeniedException.class, e -> {
                    assertThat(e.reason().code()).isEqualTo("not-approver");
                    assertThat(e.reason().message()).isEqualTo("only approvers may write this");
                    assertThat(e.reason().path()).isEqualTo("$.sub");
                });

        assertThat(total().asInt()).isEqualTo(before);
        assertThat(service.getState("authz", null).path("sub").asInt()).isEqualTo(10);
        assertThat(audited).isEmpty();
    }

    @Test
    void a_denied_patch_changes_nothing_and_an_empty_patch_is_not_submitted() throws Exception {
        service.setAuthorizationHook(recording(AuthorizationDecision.deny("no", "no")));
        assertThatThrownBy(() -> service.patchMutate("authz",
                MAPPER.readTree("[{\"op\":\"add\",\"path\":\"/sub\",\"value\":99}]")))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(service.getState("authz", null).path("sub").asInt()).isEqualTo(10);

        seen.clear();
        service.patchMutate("authz", MAPPER.readTree("[]"));   // no write, hook not asked
        assertThat(seen).isEmpty();
    }

    @Test
    void a_throwing_hook_fails_closed_with_a_generic_reason() {
        service.setAuthorizationHook(r -> { throw new IllegalStateException("db is down: secret-detail"); });

        assertThatThrownBy(() -> service.mutate("authz", Map.of("$.sub", NF.numberNode(50))))
                .isInstanceOfSatisfying(AuthorizationDeniedException.class, e -> {
                    assertThat(e.reason().code()).isEqualTo(ModelService.HOOK_ERROR_CODE);
                    assertThat(e.getMessage()).doesNotContain("secret-detail");
                });
        assertThat(service.getState("authz", null).path("sub").asInt()).isEqualTo(10);
    }

    @Test
    void a_hook_returning_null_fails_closed() {
        service.setAuthorizationHook(r -> null);
        assertThatThrownBy(() -> service.mutate("authz", Map.of("$.sub", NF.numberNode(50))))
                .isInstanceOfSatisfying(AuthorizationDeniedException.class,
                        e -> assertThat(e.reason().code()).isEqualTo(ModelService.HOOK_ERROR_CODE));
    }

    @Test
    void hook_runs_before_constraints_so_an_unauthorized_and_invalid_write_is_reported_as_unauthorized() {
        service.setAuthorizationHook(recording(AuthorizationDecision.deny("no", "no")));
        // 500 would violate the rollback constraint "total <= 100"
        assertThatThrownBy(() -> service.mutate("authz", Map.of("$.sub", NF.numberNode(500))))
                .isInstanceOf(AuthorizationDeniedException.class);

        // an authorized write that violates the constraint still hits the constraint
        service.setAuthorizationHook(recording(AuthorizationDecision.allow()));
        assertThatThrownBy(() -> service.mutate("authz", Map.of("$.sub", NF.numberNode(500))))
                .isInstanceOf(ConstraintEvaluator.ConstraintViolationException.class);
    }

    @Test
    void foldback_is_visible_to_the_hook_with_its_source_and_no_actor_and_is_allowed_through_when_the_policy_allows_it() {
        service.mutate("authz", Map.of("$.go", NF.booleanNode(true)));
        audited.clear();
        // Policy: clients may not write $.result, but fold-back may.
        service.setAuthorizationHook(r -> {
            seen.add(r);
            return "foldback".equals(r.source()) ? AuthorizationDecision.allow()
                    : AuthorizationDecision.deny("forbidden", "clients may not write the result");
        });

        EffectDispatcher.FoldbackDecision d = service.completeFoldback("authz", "e1", NullNode.getInstance(),
                Map.of("$.result", NF.textNode("done")), Map.of());

        assertThat(d).isEqualTo(EffectDispatcher.FoldbackDecision.CURRENT);
        assertThat(service.getState("authz", null).path("result").asText()).isEqualTo("done");
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).source()).isEqualTo("foldback");
        assertThat(seen.get(0).actor()).isNull();
        assertThat(seen.get(0).paths()).containsExactly("$.result");
        assertThat(audited).containsExactly("foldback");

        // The same write from a client is refused.
        assertThatThrownBy(() -> service.mutate("authz", Map.of("$.result", NF.textNode("forged")), "mallory"))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(service.getState("authz", null).path("result").asText()).isEqualTo("done");
    }

    @Test
    void a_denied_foldback_throws_and_changes_nothing() {
        service.mutate("authz", Map.of("$.go", NF.booleanNode(true)));
        service.setAuthorizationHook(recording(AuthorizationDecision.deny("no", "no")));
        assertThatThrownBy(() -> service.completeFoldback("authz", "e1", NullNode.getInstance(),
                Map.of("$.result", NF.textNode("x")), Map.of()))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(service.getState("authz", null).has("result")).isFalse();
    }

    @Test
    void evolve_restore_and_init_are_visible_to_the_hook_and_deniable() throws Exception {
        List<String> sources = new ArrayList<>();
        service.setAuthorizationHook(r -> { sources.add(r.source()); return AuthorizationDecision.deny("no", "no"); });

        Snapshot snap = service.snapshot("authz");
        assertThatThrownBy(() -> service.restore("authz", snap, "alice"))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.evolveSpec("authz", MAPPER.readValue("{\"newVersion\":\"1.0.1\"}", SpecEvolution.class), "alice"))
                .isInstanceOf(AuthorizationDeniedException.class);
        ModelSpec other = MAPPER.readValue(SPEC.replace("\"authz\"", "\"authz2\""), ModelSpec.class);
        assertThatThrownBy(() -> service.createModel(other, "alice"))
                .isInstanceOf(AuthorizationDeniedException.class);

        assertThat(sources).containsExactly("restore", "evolve", "init");
        assertThat(service.listModels()).doesNotContain("authz2");   // nothing registered

        // Allowing those sources lets the paths through.
        service.setAuthorizationHook(AuthorizationHook.ALLOW_ALL);
        service.createModel(other, "alice");
        assertThat(service.listModels()).contains("authz2");
    }

    @Test
    void the_hook_gets_a_copy_so_it_cannot_alter_the_write() throws Exception {
        service.setAuthorizationHook(r -> {
            ((com.fasterxml.jackson.databind.node.ObjectNode) r.values().get("$.o")).put("evil", 1);
            return AuthorizationDecision.allow();
        });
        service.mutate("authz", Map.of("$.o", MAPPER.readTree("{\"ok\":1}")));
        assertThat(service.getState("authz", null).path("o").has("evil")).isFalse();
        assertThat(service.getState("authz", null).path("o").path("ok").asInt()).isEqualTo(1);
    }

    @Test
    void set_hook_null_restores_allow_all() {
        service.setAuthorizationHook(recording(AuthorizationDecision.deny("no", "no")));
        service.setAuthorizationHook(null);
        service.mutate("authz", Map.of("$.sub", NF.numberNode(5)));
        assertThat(service.getState("authz", null).path("sub").asInt()).isEqualTo(5);
    }

    /** Discovered through a META-INF/services file on a test-only class loader. */
    public static final class DenyAllProvider implements AuthorizationHook {
        public DenyAllProvider() {}
        @Override public AuthorizationDecision authorize(WriteRequest request) {
            return AuthorizationDecision.deny("discovered", "provider says no");
        }
    }

    @Test
    void a_hook_is_discoverable_through_service_loader() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("hook-sl");
        java.nio.file.Path svc = dir.resolve("META-INF/services");
        java.nio.file.Files.createDirectories(svc);
        java.nio.file.Files.writeString(svc.resolve(AuthorizationHook.class.getName()),
                DenyAllProvider.class.getName());
        ClassLoader prev = Thread.currentThread().getContextClassLoader();
        try (java.net.URLClassLoader cl = new java.net.URLClassLoader(
                new java.net.URL[]{dir.toUri().toURL()}, prev)) {
            Thread.currentThread().setContextClassLoader(cl);
            ModelService discovering = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
            assertThat(discovering.authorizationHook()).isInstanceOf(DenyAllProvider.class);
            assertThatThrownBy(() -> discovering.createModel(MAPPER.readValue(SPEC, ModelSpec.class)))
                    .isInstanceOfSatisfying(AuthorizationDeniedException.class,
                            e -> assertThat(e.reason().code()).isEqualTo("discovered"));
        } finally {
            Thread.currentThread().setContextClassLoader(prev);
        }
    }

    @Test
    void the_actor_reaches_the_audit_sink_and_foldback_has_none() {
        List<String> actors = new CopyOnWriteArrayList<>();
        service.setAuditSink(new ModelService.AuditSink() {
            @Override public void record(String m, String v, String source,
                                         Map<String, JsonNode> mu, org.json_kula.valem.core.engine.ModelRuntime.MutationResult r,
                                         java.time.Instant at) { actors.add("legacy"); }
            @Override public void record(String m, String v, String source, String actor,
                                         Map<String, JsonNode> mu, org.json_kula.valem.core.engine.ModelRuntime.MutationResult r,
                                         java.time.Instant at) { actors.add(source + ":" + actor); }
        });
        service.mutate("authz", Map.of("$.go", NF.booleanNode(true)), "alice");
        service.mutate("authz", Map.of("$.sub", NF.numberNode(3)));
        service.completeFoldback("authz", "e1", NullNode.getInstance(), Map.of("$.result", NF.textNode("x")), Map.of());
        assertThat(actors).containsExactly("client:alice", "client:null", "foldback:null");
    }
}
