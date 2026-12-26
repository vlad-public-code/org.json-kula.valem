package org.json_kula.valem.core.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.graph.CompiledModel;
import org.json_kula.valem.core.graph.ModelSpecCompiler;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.ModelState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A derived value must not depend on how the document got to its current state. Each expression is
 * kept up to date through a series of single-field edits, and after every edit compared with a new
 * model that was given the whole document at once.
 *
 * <p>Most of the expressions step through an array without a wildcard, which is how JSONata is
 * normally written: {@code xs.n} reads the {@code n} of every element. The edits name one element.
 */
class IncrementalMatchesFreshTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String ELEMENTS = "[" + element("A") + "," + element("B") + "]";

    /** Each edit is applied on top of the ones before it. */
    private static final String[][] EDITS = {
            {"$.xs[1].t", "\"B2\""},
            {"$.xs[1].sub.q", "9"},
            {"$.xs[1].sub.deep.z", "8"},
            {"$.xs[1].n", "7"},
            {"$.xs[1].ys[1].k", "6"},
            {"$.xs[0].ys[0].o.p", "5"},
            {"$.xs[1].ys[1].w", "false"},
            {"$.xs[1].on", "false"},
            {"$.xs[1].sub", "{\"q\":4}"},
            {"$.xs[1]", element("C")},
            {"$.o.xs[1].t", "\"B2\""},
            {"$.o.xs[1].sub.q", "9"},
            {"$.o.xs[1].n", "7"},
            {"$.o.xs[1].ys[1].k", "6"},
            {"$.o.xs[0].ys[0].o.p", "5"},
            {"$.o.xs[1].on", "false"},
            {"$.o.xs[1]", element("C")},
            {"$.o.m.k1.v", "9"},
            {"$.o.rate", "4"},
            {"$.rate", "1"},
    };

    @ParameterizedTest
    @ValueSource(strings = {
            // plain navigation through an array
            "xs", "xs.t", "$sum(xs.n)", "xs.sub", "xs.sub.q", "$sum(xs.ys.k)", "xs.ys.o", "o.xs.t",
            "[o.xs.t]", "{'a': o.xs.sub.q}", "$append(o.xs.t, xs.t)", "$merge(o.xs.sub)", "o.xs.t[0]",
            // filters
            "xs[on=true].t", "xs[on=true].sub", "o.xs[on=true]", "$count(o.xs[on=true])",
            "xs.ys[k=2].o", "xs[on=true].ys[w=true]", "o.xs.ys[o.p=2].k", "xs[$count(ys[w=true])=2].t",
            "xs[on ? n=2 : false].t", "o[rate=3].xs.t", "xs[n < $$.rate].t",
            "(o.xs[on=true]).sub.q", "(o.xs[on=true])[0].sub",
            // mapping
            "xs.{'t': t, 'q': sub.q}", "xs[on=true].{'t': t}", "xs.(sub)", "xs.(n * $$.rate)",
            "o.xs[on=true].(t & sub.q)", "$sum(o.xs[on=true].(n * sub.q))", "o.xs.ys.(k + o.p)",
            "o.xs.($sum(ys.k))", "o.xs.$string(sub)", "o.{'a': xs[on=true].t}", "o.(xs.t)",
            // functions, sorting, grouping, binding
            "$map(o.xs[on=true], function($x){$x.sub.q})", "$filter(o.xs, function($x){$x.sub.q=1}).t",
            "o.xs^(t).sub", "o.xs^(>sub.q).t", "o.xs{t: sub.q}", "o.xs[on=true]{t: n}",
            "($x := o.xs[on=true]; $x.t)", "o.($x := xs; $x[on=true].t)", "o.xs#$i.t",
            // wildcards and the parent operator
            "xs.*", "o.m.*.v", "$sum(o.m.*.v)", "o.**.q", "xs.ys.%.t",
            // indices
            "xs[1].sub.deep", "o.xs[-1].sub", "o.xs[0].ys[0].o.p"
    })
    void expression(String expr) throws Exception {
        String spec = spec(derivation("$.result", expr));
        ModelRuntime incremental = runtime(spec);
        incremental.mutate(initial());

        for (String[] edit : EDITS) {
            incremental.mutate(edit[0], MAPPER.readTree(edit[1]));

            ObjectNode state = incremental.fullState();
            JsonNode actual = state.remove("result");
            assertThat(actual).as("%s after writing %s", expr, edit[0])
                    .isEqualTo(fresh(spec, state).get("result"));
        }
    }

    @Test
    void a_reader_of_the_whole_array_sees_the_values_derived_for_its_elements() throws Exception {
        ModelRuntime rt = runtime(spec(
                derivation("$.xs[*].line", "$parent.n * rate"),
                derivation("$.text", "$string(xs)"),
                derivation("$.large", "$count(xs[line > 10])")));
        rt.mutate(initial());
        assertThat(rt.getValue("$.text").asText()).contains("\"line\":6");
        assertThat(rt.getValue("$.large").asInt()).isZero();

        rt.mutate("$.rate", MAPPER.readTree("100"));

        assertThat(rt.getValue("$.text").asText()).contains("\"line\":200");
        assertThat(rt.getValue("$.large").asInt()).isEqualTo(2);
    }

    @Test
    void a_reader_inside_a_derived_object_follows_it() throws Exception {
        ModelRuntime rt = runtime(spec(
                derivation("$.double", "summary.total * 2"),
                derivation("$.summary", "{'total': $sum(xs.n)}")));
        rt.mutate(initial());
        assertThat(rt.getValue("$.double").asInt()).isEqualTo(8);

        rt.mutate("$.xs[1].n", MAPPER.readTree("10"));

        assertThat(rt.getValue("$.double").asInt()).isEqualTo(24);
    }

    @Test
    void a_per_element_derivation_may_read_the_array_it_belongs_to() throws Exception {
        // "xs" contains the derived "rank", which must not be reported as a cycle
        ModelRuntime rt = runtime(spec(
                derivation("$.xs[*].rank", "$count(xs) - $parent.n")));
        rt.mutate(initial());

        assertThat(rt.getValue("$.xs[1].rank").asInt()).isZero();
        rt.mutate("$.xs[1].n", MAPPER.readTree("1"));
        assertThat(rt.getValue("$.xs[1].rank").asInt()).isEqualTo(1);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String element(String t) {
        return """
                {"t":"%s","on":true,"n":2,"sub":{"q":1,"deep":{"z":1}},
                 "ys":[{"k":1,"w":true,"o":{"p":1}},{"k":2,"w":true,"o":{"p":2}}]}""".formatted(t);
    }

    private static Map<String, JsonNode> initial() throws Exception {
        return Map.of(
                "$.xs", MAPPER.readTree(ELEMENTS),
                "$.o", MAPPER.readTree("{\"xs\":" + ELEMENTS + ",\"rate\":3,\"m\":{\"k1\":{\"v\":1},\"k2\":{\"v\":2}}}"),
                "$.rate", MAPPER.readTree("3"));
    }

    private static ObjectNode fresh(String spec, ObjectNode document) throws Exception {
        ModelRuntime rt = runtime(spec);
        Map<String, JsonNode> writes = new LinkedHashMap<>();
        document.fields().forEachRemaining(f -> writes.put("$." + f.getKey(), f.getValue()));
        rt.mutate(writes);
        return rt.fullState();
    }

    private static String derivation(String path, String expr) throws Exception {
        return MAPPER.writeValueAsString(Map.of("path", path, "expr", expr));
    }

    private static String spec(String... derivations) {
        return "{\"id\":\"m\",\"schema\":{},\"derivations\":[" + String.join(",", derivations) + "]}";
    }

    private static ModelRuntime runtime(String json) throws Exception {
        CompiledModel model = ModelSpecCompiler.compile(MAPPER.readValue(json, ModelSpec.class));
        return new ModelRuntime(model, new ModelState(model, new InMemoryBlobStore()));
    }
}
