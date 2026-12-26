package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.service.AuthorizationDecision;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.json_kula.valem.service.WriteRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Provider tools are registered after the built-ins, callable, validated like built-ins, and never shadow. */
class McpToolProviderTest {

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

    /** A read tool and a write tool; the write goes through ModelOperations, so the hook applies to it. */
    static McpToolProvider sample() {
        return ctx -> List.of(
                new McpTool("ext_model_count", "Model count", "How many models exist.", schema(),
                        McpToolAnnotations.reads(),
                        (args, actor) -> MAPPER.createObjectNode()
                                .put("count", ctx.models().listModels().size())
                                .put("actor", actor)),
                new McpTool("ext_set_flag", "Set flag", "Sets $.flag on model m.", schema(),
                        McpToolAnnotations.write(true),
                        (args, actor) -> {
                            ctx.models().mutate("m", java.util.Map.of("$.flag", MAPPER.getNodeFactory().booleanNode(true)),
                                    actor);
                            return MAPPER.createObjectNode().put("ok", true);
                        }));
    }

    private static JsonNode body(ObjectNode result) throws Exception {
        return result.has("structuredContent") ? result.get("structuredContent")
                : MAPPER.readTree(result.path("content").get(0).path("text").asText());
    }

    @Test
    void a_provider_tool_is_listed_after_the_builtins_with_its_annotations_and_an_actor_argument() {
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(sample()));
        List<String> names = registry.toolNames();
        assertThat(names).contains("ext_model_count", "ext_set_flag", "mutate");
        assertThat(names.indexOf("ext_model_count")).isGreaterThan(names.indexOf("mutate"));
        assertThat(names.subList(names.size() - 2, names.size())).containsExactly("ext_model_count", "ext_set_flag");

        JsonNode listed = null;
        for (JsonNode t : registry.listNode()) if (t.path("name").asText().equals("ext_model_count")) listed = t;
        assertThat(listed).isNotNull();
        assertThat(listed.path("annotations").path("readOnlyHint").asBoolean()).isTrue();
        assertThat(listed.path("annotations").path("destructiveHint").asBoolean()).isFalse();
        assertThat(listed.path("inputSchema").path("properties").has("actor")).isTrue();
        assertThat(listed.path("inputSchema").path("properties").has("note")).isTrue();
    }

    @Test
    void a_provider_tool_is_callable_and_receives_the_validated_actor() throws Exception {
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(sample()));
        ObjectNode args = MAPPER.createObjectNode().put("actor", "  alice ");
        ObjectNode result = registry.call("ext_model_count", args);
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(body(result).path("count").asInt()).isEqualTo(1);
        assertThat(body(result).path("actor").asText()).isEqualTo("alice");
        assertThat(body(registry.call("ext_model_count", MAPPER.createObjectNode())).path("actor").isNull()).isTrue();
    }

    @Test
    void a_non_string_actor_is_an_error_for_a_provider_tool_just_like_a_builtin() {
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(sample()));
        ObjectNode args = MAPPER.createObjectNode();
        args.putObject("actor");
        ObjectNode result = registry.call("ext_model_count", args);
        assertThat(result.path("isError").asBoolean()).isTrue();
    }

    @Test
    void a_provider_tool_cannot_bypass_the_authorization_hook() throws Exception {
        List<WriteRequest> seen = new ArrayList<>();
        service.setAuthorizationHook(r -> {
            seen.add(r);
            return "approver".equals(r.actor()) ? AuthorizationDecision.allow()
                    : AuthorizationDecision.deny("not-approver", "only approvers may write", "$.flag");
        });
        ToolRegistry registry = new ToolRegistry(service, MAPPER, List.of(sample()));

        ObjectNode denied = registry.call("ext_set_flag", MAPPER.createObjectNode().put("actor", "mallory"));
        assertThat(denied.path("isError").asBoolean()).isTrue();
        assertThat(body(denied).path("reason").path("code").asText()).isEqualTo("not-approver");
        assertThat(service.getState("m", null).has("flag")).isFalse();

        ObjectNode allowed = registry.call("ext_set_flag", MAPPER.createObjectNode().put("actor", "approver"));
        assertThat(allowed.path("isError").asBoolean()).isFalse();
        assertThat(service.getState("m", null).path("flag").asBoolean()).isTrue();
        assertThat(seen).extracting(WriteRequest::actor).containsExactly("mallory", "approver");
        assertThat(seen).extracting(WriteRequest::source).containsOnly("client");
    }

    @Test
    void a_name_clash_with_a_builtin_fails_startup_naming_both_sides() {
        McpToolProvider clash = ctx -> List.of(new McpTool("mutate", "x", "x", schema(),
                McpToolAnnotations.reads(), (a, actor) -> "x"));
        assertThatThrownBy(() -> new ToolRegistry(service, MAPPER, List.of(clash)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'mutate'")
                .hasMessageContaining("the built-in tools")
                .hasMessageContaining("never shadows");
        assertThatThrownBy(() -> new McpServer(service, MAPPER, List.of(clash)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_name_clash_between_two_providers_fails_startup() {
        McpToolProvider one = ctx -> List.of(new McpTool("dup", "x", "x", schema(),
                McpToolAnnotations.reads(), (a, actor) -> 1));
        McpToolProvider two = ctx -> List.of(new McpTool("dup", "y", "y", schema(),
                McpToolAnnotations.reads(), (a, actor) -> 2));
        assertThatThrownBy(() -> new ToolRegistry(service, MAPPER, List.of(one, two)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'dup'")
                .hasMessageContaining("already registered");
    }

    @Test
    void annotations_and_names_are_required() {
        assertThatThrownBy(() -> new McpTool("t", "t", "t", schema(), null, (a, actor) -> 1))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("annotations");
        assertThatThrownBy(() -> new McpTool("bad name", "t", "t", schema(), McpToolAnnotations.reads(),
                (a, actor) -> 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpToolAnnotations(true, true, false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void the_server_lists_a_provider_tool_over_the_protocol() throws Exception {
        McpServer server = new McpServer(service, MAPPER, List.of(sample()));
        JsonNode resp = server.handle(MAPPER.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        List<String> names = new ArrayList<>();
        resp.path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("ext_model_count", "ext_set_flag");
        JsonNode call = server.handle(MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"ext_model_count\",\"arguments\":{}}}"));
        assertThat(call.path("result").path("isError").asBoolean()).isFalse();
    }

    /** Public, no-arg constructor: what ServiceLoader needs. */
    public static final class Discovered implements McpToolProvider {
        @Override public List<McpTool> tools(McpToolContext ctx) {
            return List.of(new McpTool("discovered_ping", "Ping", "Pong.", schema(), McpToolAnnotations.reads(),
                    (args, actor) -> MAPPER.createObjectNode().put("pong", true)));
        }
    }

    @Test
    void a_provider_listed_in_META_INF_services_is_discovered_without_any_wiring(@TempDir Path dir) throws Exception {
        Path services = Files.createDirectories(dir.resolve("META-INF/services"));
        Files.writeString(services.resolve(McpToolProvider.class.getName()), Discovered.class.getName() + "\n");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, previous)) {
            Thread.currentThread().setContextClassLoader(loader);
            ToolRegistry registry = new ToolRegistry(service, MAPPER);
            assertThat(registry.toolNames()).contains("discovered_ping");
            assertThat(registry.call("discovered_ping", MAPPER.createObjectNode()).path("isError").asBoolean()).isFalse();

            // The same class supplied explicitly (a Spring bean) AND discovered is registered once, not a clash.
            McpServer server = new McpServer(service, MAPPER, List.of(new Discovered()));
            JsonNode resp = server.handle(MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
            long count = 0;
            for (JsonNode t : resp.path("result").path("tools")) {
                if (t.path("name").asText().equals("discovered_ping")) count++;
            }
            assertThat(count).isEqualTo(1);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void deleting_a_model_through_the_mcp_tool_fires_the_delete_listener_and_a_denied_one_does_not() throws Exception {
        List<String> fired = new ArrayList<>();
        service.addDeleteListener(fired::add);
        ToolRegistry registry = new ToolRegistry(service, MAPPER);

        service.setAuthorizationHook(r -> "admin".equals(r.actor()) ? AuthorizationDecision.allow()
                : AuthorizationDecision.deny("not-admin", "only admins may delete"));
        ObjectNode denied = registry.call("delete_model", MAPPER.createObjectNode().put("id", "m").put("actor", "mallory"));
        assertThat(denied.path("isError").asBoolean()).isTrue();
        assertThat(fired).isEmpty();

        ObjectNode ok = registry.call("delete_model", MAPPER.createObjectNode().put("id", "m").put("actor", "admin"));
        assertThat(ok.path("isError").asBoolean()).isFalse();
        assertThat(fired).containsExactly("m");
    }
}
