package org.json_kula.valem.core.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.engine.spi.SpecValidatorExtension;
import org.json_kula.valem.core.engine.spi.SpecValidatorExtensionRegistry;
import org.json_kula.valem.core.graph.ModelSpecValidator.ValidationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ModelSpecExtensionsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static final String BASE = """
            {"id":"m","schema":{"type":"object","properties":{"a":{"type":"number"}}}""";

    /** Evolution validates the evolved spec, so the sections used here must be claimed. */
    @BeforeEach
    void claimSections() {
        SpecValidatorExtensionRegistry.configure(List.of(new SpecValidatorExtension() {
            @Override public java.util.Set<String> sections() { return java.util.Set.of("s", "t", "u"); }
            @Override public List<ValidationError> validate(ModelSpec spec,
                    org.json_kula.valem.core.engine.spi.SpecValidationContext ctx) { return List.of(); }
        }));
    }

    @AfterEach
    void unclaim() {
        SpecValidatorExtensionRegistry.configure(List.<SpecValidatorExtension>of());
    }

    private static ModelSpec parse(String json) throws Exception {
        return M.readValue(json, ModelSpec.class);
    }

    @Test
    void unknown_section_round_trips_through_json_in_order() throws Exception {
        ModelSpec spec = parse(BASE + ",\"zeta\":{\"x\":1},\"alpha\":[1,2]}");
        assertThat(spec.extensions().keySet()).containsExactly("zeta", "alpha");
        JsonNode out = M.readTree(M.writeValueAsString(spec));
        assertThat(out.get("zeta").get("x").asInt()).isEqualTo(1);
        assertThat(out.get("alpha")).hasSize(2);
        assertThat(out.has("extensions")).isFalse();
        assertThat(M.readTree(M.writeValueAsString(parse(M.writeValueAsString(spec))))).isEqualTo(out);
    }

    @Test
    void spec_without_extensions_serializes_as_before() throws Exception {
        ModelSpec spec = parse(BASE + "}");
        assertThat(spec.extensions()).isEmpty();
        JsonNode out = M.readTree(M.writeValueAsString(spec));
        List<String> names = new ArrayList<>();
        out.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactlyInAnyOrder("id", "version", "schema", "derivations",
                "metaDerivations", "constraints", "tests", "defaultValues", "constants",
                "viewDefinition", "effects", "template", "lineage", "library");
    }

    @Test
    void underscore_keys_are_ignored_not_captured() throws Exception {
        ModelSpec spec = parse(BASE + ",\"_name\":\"x\",\"_description\":\"y\",\"keep\":true}");
        assertThat(spec.extensions().keySet()).containsExactly("keep");
        assertThat(M.readTree(M.writeValueAsString(spec)).has("_name")).isFalse();
    }

    @Test
    void legacy_removed_keys_still_throw() {
        assertThrows(Exception.class, () -> parse(BASE + ",\"initialState\":{\"a\":1}}"));
        assertThrows(Exception.class, () -> parse(BASE + ",\"actions\":[{}]}"));
    }

    @Test
    void extensions_map_is_immutable_and_never_null() throws Exception {
        ModelSpec spec = parse(BASE + ",\"s\":{}}");
        assertThrows(UnsupportedOperationException.class,
                () -> spec.extensions().put("k", M.nullNode()));
        assertThat(new ModelSpec("m", null, spec.schema(), null, null, null, null, null, null, null,
                null, null, null, null, null).extensions()).isEmpty();
    }

    @Test
    void copiers_keep_extensions() throws Exception {
        ModelSpec spec = parse(BASE + ",\"s\":{\"v\":1}}");
        assertThat(spec.withId("n").extensions()).isEqualTo(spec.extensions());
        assertThat(spec.withLibrary(null).extensions()).isEqualTo(spec.extensions());
        assertThat(spec.withEffects(List.of()).extensions()).isEqualTo(spec.extensions());
        ObjectNode other = M.createObjectNode().put("v", 2);
        assertThat(spec.withExtensions(Map.of("s", other)).extensions().get("s")).isEqualTo(other);
    }

    @Test
    void evolution_without_extension_fields_keeps_them() throws Exception {
        ModelSpec spec = parse(BASE + ",\"s\":{\"v\":1}}");
        SpecEvolution evo = M.readValue("{\"newVersion\":\"2.0.0\"}", SpecEvolution.class);
        ModelSpec evolved = evo.applyTo(spec);
        assertThat(evolved.version()).isEqualTo("2.0.0");
        assertThat(evolved.extensions()).isEqualTo(spec.extensions());
    }

    @Test
    void evolution_upserts_and_removes_extensions() throws Exception {
        ModelSpec spec = parse(BASE + ",\"s\":{\"v\":1},\"t\":1}");
        SpecEvolution evo = M.readValue(
                "{\"upsertExtensions\":{\"s\":{\"v\":2},\"u\":[true]},\"removeExtensions\":[\"t\"]}",
                SpecEvolution.class);
        ModelSpec evolved = evo.applyTo(spec);
        assertThat(evolved.extensions().keySet()).containsExactly("s", "u");
        assertThat(evolved.extensions().get("s").get("v").asInt()).isEqualTo(2);
                assertThat(evo.touchesSchema()).isFalse();   // stranded-data logic is unaffected
    }

    @Test
    void evolution_rejects_underscore_extension_name() throws Exception {
        ModelSpec spec = parse(BASE + "}");
        SpecEvolution evo = M.readValue("{\"upsertExtensions\":{\"_x\":{}}}", SpecEvolution.class);
        assertThrows(IllegalArgumentException.class, () -> evo.applyTo(spec));
    }

    @Test
    void withExtensions_rejects_names_colliding_with_builtin_or_legacy_keys() throws Exception {
        ModelSpec spec = parse(BASE + "}");
        for (String name : List.of("derivations", "schema", "id", "constants", "initialState", "actions")) {
            Map<String, JsonNode> ext = Map.of(name, M.readTree("{}"));
            Throwable t = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> spec.withExtensions(ext), name);
            assertThat(t.getMessage()).contains(name).contains("collides");
        }
        assertThat(spec.withExtensions(Map.of("s", M.readTree("{}"))).extensions()).containsKey("s");
    }

    @Test
    void evolution_rejects_extension_names_colliding_with_builtin_or_legacy_keys() throws Exception {
        ModelSpec spec = parse(BASE + "}");
        for (String name : List.of("derivations", "metaDerivations", "initialState", "actions")) {
            SpecEvolution ev = M.readValue("{\"upsertExtensions\":{\"" + name + "\":{}}}", SpecEvolution.class);
            Throwable t = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ev.applyTo(spec), name);
            assertThat(t.getMessage()).contains(name);
        }
    }

    @Test
    void throwing_sections_is_reported_as_an_error() throws Exception {
        SpecValidatorExtensionRegistry.configure(List.of(new SpecValidatorExtension() {
            @Override public java.util.Set<String> sections() { throw new IllegalStateException("boom"); }
            @Override public List<ValidationError> validate(ModelSpec spec,
                    org.json_kula.valem.core.engine.spi.SpecValidationContext ctx) { return List.of(); }
        }));
        var result = ModelSpecValidator.validate(parse(BASE + "}"));
        assertThat(result.errors()).anyMatch(e -> e.location().equals("extensions")
                && e.message().contains("sections()") && e.message().contains("boom"));
    }
}
