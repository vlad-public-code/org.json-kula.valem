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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The optional {@code actor} tool argument reaches the authorization hook; a refusal is a structured tool error. */
class ToolRegistryActorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ModelService service;
    private ToolRegistry registry;
    private final List<WriteRequest> seen = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        registry = new ToolRegistry(service, MAPPER);
        service.createModel(MAPPER.readValue("{\"id\":\"m\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
        service.setAuthorizationHook(r -> {
            seen.add(r);
            return "approver".equals(r.actor())
                    ? AuthorizationDecision.allow()
                    : AuthorizationDecision.deny("not-approver", "only approvers may write", "$.approval");
        });
    }

    private ObjectNode mutateArgs(String actor) {
        ObjectNode args = MAPPER.createObjectNode();
        args.put("id", "m");
        args.putObject("mutations").put("$.approval", "yes");
        if (actor != null) args.put("actor", actor);
        return args;
    }

    private JsonNode body(ObjectNode result) throws Exception {
        return result.has("structuredContent") ? result.get("structuredContent")
                : MAPPER.readTree(result.path("content").get(0).path("text").asText());
    }

    @Test
    void mutate_and_patch_declare_an_optional_actor_argument() {
        for (JsonNode t : registry.listNode()) {
            String name = t.path("name").asText();
            if (name.equals("mutate") || name.equals("patch_model")) {
                assertThat(t.path("inputSchema").path("properties").has("actor")).as(name).isTrue();
                assertThat(t.path("inputSchema").path("required").toString()).as(name).doesNotContain("actor");
            }
        }
    }

    @Test
    void the_actor_argument_reaches_the_hook_and_an_allowed_write_succeeds() {
        ObjectNode result = registry.call("mutate", mutateArgs("approver"));
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).actor()).isEqualTo("approver");
        assertThat(seen.get(0).source()).isEqualTo("client");
    }

    @Test
    void a_refusal_is_a_tool_error_carrying_the_structured_reason() throws Exception {
        ObjectNode result = registry.call("mutate", mutateArgs("mallory"));
        assertThat(result.path("isError").asBoolean()).isTrue();
        JsonNode err = body(result);
        assertThat(err.path("error").asText()).isEqualTo("Forbidden");
        assertThat(err.path("reason").path("code").asText()).isEqualTo("not-approver");
        assertThat(err.path("reason").path("message").asText()).isEqualTo("only approvers may write");
        assertThat(err.path("reason").path("path").asText()).isEqualTo("$.approval");
        assertThat(service.getState("m", null).has("approval")).isFalse();
    }

    @Test
    void omitting_the_actor_means_no_actor_and_patch_is_covered_too() throws Exception {
        ObjectNode noActor = registry.call("mutate", mutateArgs(null));
        assertThat(noActor.path("isError").asBoolean()).isTrue();
        assertThat(seen.get(0).actor()).isNull();

        ObjectNode patch = MAPPER.createObjectNode();
        patch.put("id", "m");
        patch.set("patch", MAPPER.readTree("[{\"op\":\"add\",\"path\":\"/approval\",\"value\":\"y\"}]"));
        patch.put("actor", "mallory");
        ObjectNode result = registry.call("patch_model", patch);
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(body(result).path("reason").path("code").asText()).isEqualTo("not-approver");
        assertThat(seen.get(1).source()).isEqualTo("patch");
        assertThat(seen.get(1).actor()).isEqualTo("mallory");
    }

    @Test
    void a_non_text_actor_is_an_error_not_silently_no_actor() {
        for (JsonNode bad : List.of(MAPPER.getNodeFactory().numberNode(5), MAPPER.getNodeFactory().booleanNode(true),
                MAPPER.createObjectNode(), MAPPER.createArrayNode())) {
            ObjectNode args = mutateArgs(null);
            args.set("actor", bad);
            ObjectNode result = registry.call("mutate", args);
            assertThat(result.path("isError").asBoolean()).as(bad.toString()).isTrue();
        }
        assertThat(seen).isEmpty();                                    // never reached the hook
        assertThat(service.getState("m", null).has("approval")).isFalse();
    }

    @Test
    void restore_evolve_create_and_delete_carry_the_actor_to_the_hook() throws Exception {
        service.setAuthorizationHook(r -> { seen.add(r); return AuthorizationDecision.allow(); });

        ObjectNode snap = MAPPER.createObjectNode();
        snap.put("id", "m");
        snap.set("snapshot", MAPPER.valueToTree(service.snapshot("m")));
        snap.put("actor", "alice");
        assertThat(registry.call("restore", snap).path("isError").asBoolean()).isFalse();

        ObjectNode evo = MAPPER.createObjectNode();
        evo.put("id", "m");
        evo.set("evolution", MAPPER.readTree("{\"newVersion\":\"1.0.1\"}"));
        evo.put("actor", "alice");
        assertThat(registry.call("evolve_spec", evo).path("isError").asBoolean()).isFalse();

        ObjectNode create = MAPPER.createObjectNode();
        create.set("spec", MAPPER.readTree("{\"id\":\"m9\",\"version\":\"1.0.0\",\"schema\":{}}"));
        create.put("actor", "alice");
        assertThat(registry.call("create_model", create).path("isError").asBoolean()).isFalse();

        ObjectNode del = MAPPER.createObjectNode();
        del.put("id", "m9");
        del.put("actor", "alice");
        assertThat(registry.call("delete_model", del).path("isError").asBoolean()).isFalse();

        assertThat(seen).extracting(WriteRequest::source).containsExactly("restore", "evolve", "init", "delete");
        assertThat(seen).allMatch(r -> "alice".equals(r.actor()));
    }
}
