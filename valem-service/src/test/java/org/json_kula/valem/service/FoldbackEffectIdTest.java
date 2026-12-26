package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** A fold-back carries the id of the effect that performs it, so a policy can tell effect a from effect b. */
class FoldbackEffectIdTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final String SPEC = """
            { "id": "two", "version": "1.0.0", "schema": {},
              "effects": [
                {"id": "a", "executor": "caller", "trigger": "go = true", "emit": "pa"},
                {"id": "b", "executor": "caller", "trigger": "go = true", "emit": "pb"} ] }
            """;

    private ModelService service;
    private final List<WriteRequest> seen = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        service.createModel(MAPPER.readValue(SPEC, ModelSpec.class));
        service.mutate("two", Map.of("$.go", NF.booleanNode(true)));
    }

    @Test
    void a_hook_allowing_foldback_only_from_effect_a_denies_effect_b_into_the_same_path() {
        service.setAuthorizationHook(r -> {
            seen.add(r);
            if (WriteSources.FOLDBACK.equals(r.source()) && r.touches("$.approval")) {
                return "a".equals(r.effectId()) ? AuthorizationDecision.allow()
                        : AuthorizationDecision.deny("wrong-effect", "only effect a may write the approval");
            }
            return AuthorizationDecision.allow();
        });

        service.completeFoldback("two", "a", NullNode.getInstance(), Map.of("$.approval", NF.textNode("yes")), Map.of());
        assertThat(service.getState("two", null).path("approval").asText()).isEqualTo("yes");

        assertThatThrownBy(() -> service.completeFoldback("two", "b", NullNode.getInstance(),
                Map.of("$.approval", NF.textNode("forged")), Map.of()))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(service.getState("two", null).path("approval").asText()).isEqualTo("yes");
        assertThat(seen).extracting(WriteRequest::effectId).containsExactly("a", "b");
    }

    @Test
    void effect_status_writes_carry_the_effect_id_when_named_and_other_sources_carry_none() {
        service.setAuthorizationHook(r -> { seen.add(r); return AuthorizationDecision.allow(); });
        service.mutate("two", Map.of("$.io.a.phase", NF.textNode("in_flight")), null, WriteSources.EFFECT_STATUS, null, "a");
        service.mutate("two", Map.of("$.io.x.phase", NF.textNode("in_flight")), null, WriteSources.EFFECT_STATUS);
        service.mutate("two", Map.of("$.n", NF.numberNode(1)), "alice");
        assertThat(seen).extracting(WriteRequest::source, WriteRequest::effectId)
                .containsExactly(tuple("effect-status", "a"), tuple("effect-status", null), tuple("client", null));
    }

    /**
     * Plugins and providers are inside the trust boundary and may pass any effectId (or none), so a policy that
     * keys on the effect must treat a NULL/unknown id as "not an effect I know" and refuse - this is the
     * reference shape of such a hook.
     */
    @Test
    void a_hook_that_treats_a_null_or_unknown_effect_id_as_unknown_fails_closed() {
        java.util.Set<String> known = java.util.Set.of("a");
        service.setAuthorizationHook(r -> {
            boolean effectBound = WriteSources.FOLDBACK.equals(r.source()) || WriteSources.EFFECT_STATUS.equals(r.source());
            if (effectBound && (r.effectId() == null || !known.contains(r.effectId()))) {
                return AuthorizationDecision.deny("unknown-effect", "effect '" + r.effectId() + "' is not known");
            }
            return AuthorizationDecision.allow();
        });

        service.mutate("two", Map.of("$.io.a.phase", NF.textNode("in_flight")), null, WriteSources.EFFECT_STATUS, null, "a");
        assertThatThrownBy(() -> service.mutate("two", Map.of("$.io.x.phase", NF.textNode("in_flight")),
                null, WriteSources.EFFECT_STATUS)).isInstanceOf(AuthorizationDeniedException.class);
        // An unknown/absent effect id never resolves to a CURRENT verdict, so no fold-back write is applied at all;
        // the unknown id that DOES name a real effect ("b") is refused by the hook.
        try {
            service.completeFoldback("two", null, NullNode.getInstance(), Map.of("$.approval", NF.textNode("x")), Map.of());
        } catch (RuntimeException expected) { /* rejected outright is fine too */ }
        assertThat(service.getState("two", null).has("approval")).isFalse();
        assertThatThrownBy(() -> service.completeFoldback("two", "b", NullNode.getInstance(),
                Map.of("$.approval", NF.textNode("x")), Map.of())).isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test
    void the_old_constructors_still_mean_no_effect_id() {
        assertThat(new WriteRequest("m", null, "client", List.of(), Map.of(), null, null).effectId()).isNull();
        assertThat(new WriteRequest("m", null, "client", List.of(), Map.of()).effectId()).isNull();
    }
}
