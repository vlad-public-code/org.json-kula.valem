package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ModelService#previewAuthorization}: the hook's own answer, with nothing written. */
class PreviewAuthorizationTest {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ModelService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        service.createModel(new ObjectMapper().readValue("{\"id\":\"m\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
        service.setAuthorizationHook(r -> !r.touches("$.approval") || "gate".equals(r.effectId()) || "ann".equals(r.actor())
                ? AuthorizationDecision.allow()
                : AuthorizationDecision.deny("guarded", "only ann or the gate", "$.approval"));
    }

    private AuthorizationDecision preview(String actor, String source, String path, String effectId) {
        return service.previewAuthorization("m", actor, source, Map.of(path, NF.textNode("yes")), effectId);
    }

    @Test
    void agrees_with_the_real_write_and_writes_nothing() {
        AuthorizationDecision denied = preview("bob", WriteSources.CLIENT, "$.approval", null);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.reason().code()).isEqualTo("guarded");
        assertThat(denied.reason().path()).isEqualTo("$.approval");
        assertThatThrownBy(() -> service.mutate("m", Map.of("$.approval", NF.textNode("yes")), "bob"))
                .isInstanceOf(AuthorizationDeniedException.class);

        assertThat(preview("ann", WriteSources.CLIENT, "$.approval", null).allowed()).isTrue();
        assertThat(service.getState("m", null).has("approval")).as("a preview writes nothing").isFalse();
    }

    @Test
    void the_effect_id_reaches_the_hook() {
        assertThat(preview(null, WriteSources.FOLDBACK, "$.approval", "gate").allowed()).isTrue();
        assertThat(preview(null, WriteSources.FOLDBACK, "$.approval", "other").allowed()).isFalse();
    }

    @Test
    void a_hook_that_throws_is_a_denial() {
        service.setAuthorizationHook(r -> { throw new IllegalStateException("boom"); });
        assertThat(preview("ann", WriteSources.CLIENT, "$.a", null).allowed()).isFalse();
    }

    @Test
    void spec_change_sources_unknown_sources_and_unknown_models_are_errors() {
        for (String source : new String[] {WriteSources.INIT, WriteSources.EVOLVE, "nonsense", null}) {
            assertThatThrownBy(() -> preview("ann", source, "$.a", null)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> service.previewAuthorization("nope", "ann", WriteSources.CLIENT, Map.of(), null))
                .isInstanceOf(ModelNotFoundException.class);
    }
}
