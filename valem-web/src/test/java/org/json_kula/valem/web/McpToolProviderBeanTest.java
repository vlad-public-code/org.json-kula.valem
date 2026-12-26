package org.json_kula.valem.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.mcp.McpTool;
import org.json_kula.valem.mcp.McpToolAnnotations;
import org.json_kula.valem.mcp.McpToolProvider;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** In the hosted /mcp mode an McpToolProvider Spring bean contributes tools; a clash fails startup. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(McpToolProviderBeanTest.ProviderConfig.class)
class McpToolProviderBeanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ObjectNode schema() {
        ObjectNode s = MAPPER.createObjectNode();
        s.put("type", "object");
        return s;
    }

    @TestConfiguration
    static class ProviderConfig {
        @Bean
        McpToolProvider beanProvider() {
            return ctx -> List.of(new McpTool("bean_model_count", "Count", "Number of models.", schema(),
                    McpToolAnnotations.reads(),
                    (args, actor) -> MAPPER.createObjectNode().put("count", ctx.models().listModels().size())));
        }
    }

    @Autowired TestRestTemplate rest;

    private JsonNode post(String body) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setAccept(List.of(MediaType.APPLICATION_JSON));
        return MAPPER.readTree(rest.postForEntity("/mcp", new HttpEntity<>(body, h), String.class).getBody());
    }

    @Test
    void a_spring_bean_provider_tool_is_listed_and_callable_over_http() throws Exception {
        JsonNode list = post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
        List<String> names = new java.util.ArrayList<>();
        list.path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("bean_model_count", "mutate");

        JsonNode call = post("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"bean_model_count\",\"arguments\":{}}}");
        assertThat(call.path("result").path("isError").asBoolean()).isFalse();
    }

    @Test
    void a_provider_clashing_with_a_builtin_fails_the_controller_startup_check() {
        McpToolProvider clash = ctx -> List.of(new McpTool("get_state", "x", "x", schema(),
                McpToolAnnotations.reads(), (a, actor) -> "x"));
        ModelService svc = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        McpHttpController controller = new McpHttpController(svc, MAPPER, "", List.of(clash));
        assertThatThrownBy(controller::verifyToolProviders)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'get_state'");
    }
}
