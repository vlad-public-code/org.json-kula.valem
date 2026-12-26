package org.json_kula.valem.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** An effect's optional free-form {@code config} is null-safe, serialized only when present, and round-trips. */
class EffectConfigRoundTripTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static final String SPEC = """
        {"id":"m","version":"1.0.0",
         "schema":{"type":"object","properties":{"go":{"type":"boolean"}}},
         "effects":[
           {"id":"withCfg","executor":"custom","trigger":"go = true","statusPath":"$.io",
            "config":{"limit":3,"nested":{"tags":["a","b"],"on":true}}},
           {"id":"noCfg","executor":"timer","trigger":"go = true","afterMs":"10","statusPath":"$.io2"}]}
        """;

    @Test
    void configIsReadFromJson() throws Exception {
        ModelSpec spec = mapper.readValue(SPEC, ModelSpec.class);
        JsonNode cfg = spec.effects().get(0).config();
        assertThat(cfg).isNotNull();
        assertThat(cfg.path("limit").asInt()).isEqualTo(3);
        assertThat(cfg.path("nested").path("tags").get(1).asText()).isEqualTo("b");
    }

    @Test
    void absentConfigIsNullAndNotSerialized() throws Exception {
        ModelSpec spec = mapper.readValue(SPEC, ModelSpec.class);
        EffectSpec plain = spec.effects().get(1);
        assertThat(plain.config()).isNull();
        assertThat(mapper.writeValueAsString(plain)).doesNotContain("config");
    }

    @Test
    void explicitJsonNullConfigIsTreatedAsAbsent() throws Exception {
        EffectSpec e = mapper.readValue(
                "{\"id\":\"e\",\"trigger\":\"true\",\"config\":null}", EffectSpec.class);
        assertThat(e.config()).isNull();
        assertThat(mapper.writeValueAsString(e)).doesNotContain("config");
    }

    @Test
    void configRoundTripsThroughModelSpecJson() throws Exception {
        ModelSpec spec = mapper.readValue(SPEC, ModelSpec.class);
        String json = mapper.writeValueAsString(spec);
        ModelSpec again = mapper.readValue(json, ModelSpec.class);
        assertThat(again.effects().get(0).config()).isEqualTo(spec.effects().get(0).config());
        assertThat(again.effects().get(1).config()).isNull();
        assertThat(mapper.writeValueAsString(again)).isEqualTo(json);
    }

    @Test
    void withOriginKeepsConfig() throws Exception {
        EffectSpec e = mapper.readValue(SPEC, ModelSpec.class).effects().get(0);
        assertThat(e.withOrigin(new EffectSpec.Origin("ref", "owner")).config()).isEqualTo(e.config());
    }
}
