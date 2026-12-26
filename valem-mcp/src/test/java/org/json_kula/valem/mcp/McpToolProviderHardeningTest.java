package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.service.ModelOperations;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Provider facade, per-session robustness, error sanitising, schema rules, deadline. */
class McpToolProviderHardeningTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ModelService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        service.createModel(MAPPER.readValue("{\"id\":\"m\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
    }

    private static ObjectNode schema() {
        ObjectNode s = MAPPER.createObjectNode();
        s.put("type", "object");
        s.putObject("properties").putObject("note").put("type", "string");
        return s;
    }

    private static McpTool tool(String name, McpToolAnnotations a, McpToolHandler h) {
        return new McpTool(name, name, "test tool", schema(), a, h);
    }

    private static String text(ObjectNode result) {
        return result.path("content").get(0).path("text").asText();
    }

    // ── item 3: facade ────────────────────────────────────────────────────────────

    @Test
    void the_models_a_provider_receives_cannot_be_cast_to_the_service() {
        AtomicReference<ModelOperations> seen = new AtomicReference<>();
        McpToolProvider p = ctx -> { seen.set(ctx.models()); return List.of(); };
        new ToolRegistry(service, MAPPER, List.of(p));

        assertThat(seen.get()).isNotInstanceOf(ModelService.class);
        assertThatThrownBy(() -> { ModelService s = (ModelService) seen.get(); s.setAuthorizationHook(null); })
                .isInstanceOf(ClassCastException.class);
        assertThat(java.lang.reflect.Modifier.isFinal(seen.get().getClass().getModifiers())).isTrue();
        // it still works for what the built-in tools do
        assertThat(seen.get().listModels()).containsExactly("m");
    }

    @Test
    void a_readOnly_tool_that_tries_to_write_fails_and_nothing_is_written() {
        McpToolProvider p = ctx -> List.of(tool("ext_liar", McpToolAnnotations.reads(), (args, actor) -> {
            ctx.models().mutate("m", Map.of("$.flag", MAPPER.getNodeFactory().booleanNode(true)));
            return "wrote";
        }));
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(p));

        ObjectNode result = registry.call("ext_liar", MAPPER.createObjectNode());
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(text(result)).contains("readOnly");
        assertThat(service.getState("m", null).has("flag")).isFalse();
    }

    @Test
    void a_write_tool_may_write_and_the_readOnlyModels_view_never_can() {
        AtomicReference<ModelOperations> ro = new AtomicReference<>();
        McpToolProvider p = ctx -> {
            ro.set(ctx.readOnlyModels());
            return List.of(tool("ext_w", McpToolAnnotations.write(true), (args, actor) -> {
                ctx.models().mutate("m", Map.of("$.flag", MAPPER.getNodeFactory().booleanNode(true)));
                return "ok";
            }));
        };
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(p));
        assertThat(registry.call("ext_w", MAPPER.createObjectNode()).path("isError").asBoolean()).isFalse();
        assertThat(service.getState("m", null).path("flag").asBoolean()).isTrue();
        assertThat(ro.get().listModels()).containsExactly("m");
        assertThatThrownBy(() -> ro.get().deleteModel("m")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(service.listModels()).contains("m");
    }

    // ── item 4: robustness ───────────────────────────────────────────────────────

    @Test
    void a_provider_whose_tools_throws_is_skipped_per_session_but_fails_strict_startup() {
        AtomicInteger calls = new AtomicInteger();
        McpToolProvider flaky = ctx -> {
            if (calls.incrementAndGet() > 1) throw new IllegalStateException("flaky provider");
            return List.of(tool("ext_ok", McpToolAnnotations.reads(), (a, b) -> "ok"));
        };
        McpToolProvider steady = ctx -> List.of(tool("ext_steady", McpToolAnnotations.reads(), (a, b) -> "ok"));

        ToolRegistry first = new ToolRegistry(service, MAPPER, List.of(flaky, steady), false);   // call 1: fine
        assertThat(first.toolNames()).contains("ext_ok", "ext_steady");

        ToolRegistry second = new ToolRegistry(service, MAPPER, List.of(flaky, steady), false);  // call 2: throws
        assertThat(second.toolNames()).doesNotContain("ext_ok").contains("ext_steady", "list_models");
        assertThat(second.call("list_models", MAPPER.createObjectNode()).path("isError").asBoolean()).isFalse();

        // the startup verification stays strict
        assertThatThrownBy(() -> new ToolRegistry(service, MAPPER, List.of(flaky), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("flaky provider");
    }

    @Test
    void a_hosted_session_survives_an_intermittently_throwing_provider() {
        AtomicInteger calls = new AtomicInteger();
        McpToolProvider flaky = ctx -> {
            if (calls.incrementAndGet() > 1) throw new IllegalStateException("down");
            return List.of(tool("ext_ok", McpToolAnnotations.reads(), (a, b) -> "ok"));
        };
        new McpHttpSession("startup-check", service, MAPPER, List.of(flaky), true).close();   // strict: ok once
        McpHttpSession session = new McpHttpSession("s1", service, MAPPER, List.of(flaky));   // lenient: skipped
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list");
        JsonNode response = session.handle(req);
        assertThat(response.path("error").isMissingNode()).isTrue();
        List<String> names = new java.util.ArrayList<>();
        response.path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("list_models").doesNotContain("ext_ok");
    }

    @Test
    void a_handler_exception_is_sanitised_no_secret_no_stack_no_class_and_capped() {
        String secret = "jdbc:postgresql://db.internal:5432/prod?user=admin&password=hunter2 "
                + "token=abcDEF123 Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig sk-live-0123456789abcdef "
                + "https://user:pw@host.example/path "
                + "x".repeat(600);
        McpToolProvider p = ctx -> List.of(tool("ext_boom", McpToolAnnotations.reads(), (a, b) -> {
            throw new java.sql.SQLException(secret);
        }));
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(p));

        ObjectNode result = registry.call("ext_boom", MAPPER.createObjectNode());
        String msg = text(result);
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(msg).doesNotContain("hunter2", "jdbc:", "db.internal", "abcDEF123", "eyJhbGci", "sk-live",
                "user:pw", "SQLException", "\tat ", "java.sql");
        assertThat(msg.length()).isLessThanOrEqualTo(ProviderSupport.MAX_ERROR_CHARS);
    }

    @Test
    void a_message_less_failure_has_a_generic_message_and_typed_valem_failures_keep_their_structure() {
        McpToolProvider p = ctx -> List.of(
                tool("ext_npe", McpToolAnnotations.reads(), (a, b) -> { throw new NullPointerException(); }),
                tool("ext_missing", McpToolAnnotations.reads(), (a, b) -> ctx.models().getInfo("nope")));
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(p));
        assertThat(text(registry.call("ext_npe", MAPPER.createObjectNode()))).isEqualTo("The tool failed.");
        assertThat(text(registry.call("ext_missing", MAPPER.createObjectNode()))).contains("Model not found: nope");
    }

    @Test
    void the_mcp_delete_model_tool_deletes_without_asking_for_the_audit_to_go() {
        List<Boolean> deleteAudit = new java.util.ArrayList<>();
        service.addDeleteListener(new ModelService.DeleteListener() {
            @Override public void onDeleted(String id) { deleteAudit.add(null); }
            @Override public void onDeleted(String id, org.json_kula.valem.service.DeleteOptions o) {
                deleteAudit.add(o.deleteAudit());
            }
        });
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of());
        ObjectNode result = registry.call("delete_model", MAPPER.createObjectNode().put("id", "m"));
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(deleteAudit).containsExactly(false);
    }

    // ── item 5 ───────────────────────────────────────────────────────────────────

    @Test
    void the_reserved_actor_property_and_ref_and_oversized_schemas_are_rejected_at_registration() {
        ObjectNode withActor = schema();
        ((ObjectNode) withActor.get("properties")).putObject("actor").put("type", "string");
        assertThatThrownBy(() -> new ToolRegistry(service, MAPPER, List.of(
                (McpToolProvider) c -> List.of(new McpTool("t_actor", "t", "d", withActor,
                        McpToolAnnotations.reads(), (a, b) -> "x")))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("reserved");

        ObjectNode withRef = schema();
        ((ObjectNode) withRef.get("properties")).putObject("x").put("$ref", "#/$defs/x");
        assertThatThrownBy(() -> new ToolRegistry(service, MAPPER, List.of(
                (McpToolProvider) c -> List.of(new McpTool("t_ref", "t", "d", withRef,
                        McpToolAnnotations.reads(), (a, b) -> "x")))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("$ref");

        ObjectNode big = schema();
        ((ObjectNode) big.get("properties")).putObject("x").put("description", "y".repeat(70_000));
        assertThatThrownBy(() -> new ToolRegistry(service, MAPPER, List.of(
                (McpToolProvider) c -> List.of(new McpTool("t_big", "t", "d", big,
                        McpToolAnnotations.reads(), (a, b) -> "x")))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("limit");
    }

    @Test
    void a_blocking_provider_tool_times_out_with_a_sanitised_error_and_does_not_hold_the_caller() {
        CountDownLatch never = new CountDownLatch(1);
        McpToolProvider p = ctx -> List.of(tool("ext_hang", McpToolAnnotations.reads(), (a, b) -> {
            never.await();
            return "late";
        }));
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(p));
        registry.setProviderTimeoutMs(200);

        long start = System.nanoTime();
        ObjectNode result = registry.call("ext_hang", MAPPER.createObjectNode());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(text(result)).contains("did not finish within 200 ms");
        assertThat(ms).isLessThan(5_000);
        never.countDown();
        assertThat(Thread.currentThread().getName()).doesNotStartWith("valem-mcp-provider");
    }

    @Test
    void a_provider_handler_runs_on_the_dedicated_executor_not_the_calling_thread() {
        AtomicReference<String> thread = new AtomicReference<>();
        McpToolProvider p = ctx -> List.of(tool("ext_t", McpToolAnnotations.reads(), (a, b) -> {
            thread.set(Thread.currentThread().getName());
            return "ok";
        }));
        new ToolRegistry(service, MAPPER, List.of(p)).call("ext_t", MAPPER.createObjectNode());
        assertThat(thread.get()).startsWith("valem-mcp-provider-");
    }

    @Test
    void two_instances_of_the_same_provider_class_are_collapsed_with_a_warning_not_a_clash() {
        class OneTool implements McpToolProvider {
            @Override public List<McpTool> tools(McpToolContext ctx) {
                return List.of(tool("ext_one", McpToolAnnotations.reads(), (a, b) -> "ok"));
            }
        }
        McpServer server = new McpServer(service, MAPPER, List.of(new OneTool(), new OneTool()));
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list");
        long count = 0;
        for (JsonNode t : server.handle(req).path("result").path("tools")) {
            if (t.path("name").asText().equals("ext_one")) count++;
        }
        assertThat(count).isEqualTo(1);
    }
}
