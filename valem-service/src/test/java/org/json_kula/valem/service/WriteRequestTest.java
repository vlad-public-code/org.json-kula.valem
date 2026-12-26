package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WriteRequestTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static WriteRequest write(String path, String json) throws Exception {
        Map<String, JsonNode> v = new LinkedHashMap<>();
        v.put(path, M.readTree(json));
        return new WriteRequest("m", null, "client", List.of(path), v);
    }

    @Test
    void leaf_paths_expand_objects_and_arrays() throws Exception {
        WriteRequest r = write("$.order", "{\"status\":\"x\",\"lines\":[{\"q\":1},{\"q\":2}],\"empty\":{}}");
        assertThat(r.leafPaths()).containsExactly(
                "$.order.status", "$.order.lines[0].q", "$.order.lines[1].q", "$.order.empty");
    }

    @Test
    void a_root_write_expands_to_top_level_leaves_and_scalars_and_nulls_are_their_own_leaf() throws Exception {
        assertThat(write("$", "{\"a\":1,\"b\":{\"c\":2}}").leafPaths()).containsExactly("$.a", "$.b.c");
        assertThat(write("$.x", "5").leafPaths()).containsExactly("$.x");
        assertThat(write("$.x", "null").leafPaths()).containsExactly("$.x");
        assertThat(write("$.x", "[]").leafPaths()).containsExactly("$.x");
    }

    @Test
    void touches_covers_self_descendants_and_ancestors_but_not_siblings() throws Exception {
        WriteRequest leaf = write("$.order.status", "\"x\"");
        assertThat(leaf.touches("$.order.status")).isTrue();
        assertThat(leaf.touches("$.order")).isTrue();            // a leaf under the prefix
        assertThat(leaf.touches("$")).isTrue();
        assertThat(leaf.touches("$.order.qty")).isFalse();
        assertThat(leaf.touches("$.orders")).isFalse();          // not a segment boundary
        assertThat(leaf.touches("$.order.status.x")).isTrue();   // the write replaces the whole value

        WriteRequest container = write("$.order", "{\"qty\":1}");
        assertThat(container.touches("$.order.status")).isTrue();   // replaces the container
        assertThat(container.touches("$.other")).isFalse();

        assertThat(write("$", "{\"q\":1}").touches("$.order.status")).isTrue();
        assertThat(write("$.items", "[1,2]").touches("$.items[1]")).isTrue();
        assertThat(write("$.items[0]", "1").touches("$.items[1]")).isFalse();
    }
}
