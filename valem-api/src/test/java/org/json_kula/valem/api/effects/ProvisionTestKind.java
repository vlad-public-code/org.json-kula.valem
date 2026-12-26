package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.engine.EffectRequest;
import org.json_kula.valem.core.engine.spi.EffectEvalContext;
import org.json_kula.valem.core.engine.spi.EffectKind;
import org.json_kula.valem.core.engine.spi.EffectValidationContext;
import org.json_kula.valem.core.model.EffectSpec;

/**
 * Test-only plugin kind: reads its free-form {@code config} (a child spec under {@code config.childSpec})
 * and hands it to the executor through {@code Plugin.params}. Registered via META-INF/services in test resources.
 */
public final class ProvisionTestKind implements EffectKind {
    public static final String KIND = "provision";

    @Override public String kind() { return KIND; }

    @Override
    public void validate(EffectSpec effect, String location, EffectValidationContext ctx) {
        if (effect.config() == null || !effect.config().path("childSpec").isObject()) {
            ctx.error(location, "provision effect requires config.childSpec");
        }
    }

    @Override
    public EffectRequest.Plugin resolve(EffectSpec effect, EffectEvalContext ctx, JsonNode dedupeKey) {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.set("config", effect.config());
        return new EffectRequest.Plugin(KIND, effect.id(), effect.statusPath(), dedupeKey,
                effect.responseSet(), params);
    }
}
