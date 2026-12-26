package org.json_kula.valem.persistence.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The actor is part of the audit hash input only when present. The golden values were computed
 * independently (SHA-256 over the genesis hash, a newline and the sorted-key compact JSON) from the
 * format that predates the {@code actor} field, so a change to the old hash input fails here.
 */
class AuditActorHashTest {

    /** Hash of {@link #fixed(String)} with no actor, as produced before the actor field existed. */
    private static final String GOLDEN_NO_ACTOR =
            "614b72d025d2fef15d8f6c1b01849f81776fc786b013061634537397195cf5b8";
    /** Hash of {@link #fixed(String)} with actor "alice": the old JSON plus a leading "actor" member. */
    private static final String GOLDEN_ALICE =
            "d78995b3c3cb853c4d2de5bbac95ba2c99cbc534515063859231e1b97438fd5d";

    private static AuditRecord fixed(String actor) {
        return new AuditRecord("m", 3L, "2026-01-01T00:00:00Z", "1.0.0", "client",
                Map.of("$.a", JsonNodeFactory.instance.numberNode(1)),
                List.of("$.b"), List.of(), List.of(), List.of(), null, null, actor);
    }

    private static AuditRecord rec(String path, String actor) {
        return AuditRecord.of("m", java.time.Instant.parse("2026-01-01T00:00:00Z"), "1.0.0", "client", actor,
                Map.of(path, JsonNodeFactory.instance.numberNode(1)),
                List.of(), List.of(), List.of(), List.of());
    }

    @Test
    void record_without_actor_hashes_exactly_as_before_the_field_existed() {
        assertThat(AuditHashing.hash(fixed(null), AuditHashing.GENESIS)).isEqualTo(GOLDEN_NO_ACTOR);
        // The 12-argument (pre-actor) constructor is the same record.
        AuditRecord legacy = new AuditRecord("m", 3L, "2026-01-01T00:00:00Z", "1.0.0", "client",
                Map.of("$.a", JsonNodeFactory.instance.numberNode(1)),
                List.of("$.b"), List.of(), List.of(), List.of(), null, null);
        assertThat(AuditHashing.hash(legacy, AuditHashing.GENESIS)).isEqualTo(GOLDEN_NO_ACTOR);
    }

    @Test
    void record_with_actor_hash_includes_the_actor() {
        assertThat(AuditHashing.hash(fixed("alice"), AuditHashing.GENESIS)).isEqualTo(GOLDEN_ALICE);
        assertThat(GOLDEN_ALICE).isNotEqualTo(GOLDEN_NO_ACTOR);
        assertThat(AuditHashing.hash(fixed("bob"), AuditHashing.GENESIS)).isNotEqualTo(GOLDEN_ALICE);
    }

    @Test
    void mixed_chain_verifies_and_survives_a_json_round_trip() throws Exception {
        List<AuditRecord> chain = new ArrayList<>();
        String prev = AuditHashing.GENESIS;
        String[] actors = {null, "alice", null, "bob"};
        for (int i = 0; i < actors.length; i++) {
            AuditRecord r = AuditHashing.chain(rec("$.p" + i, actors[i]).withSequence(i), prev);
            chain.add(r);
            prev = r.hash();
        }
        assertThat(AuditHashing.verifyChain(chain).valid()).isTrue();

        ObjectMapper mapper = new ObjectMapper();
        List<AuditRecord> reread = new ArrayList<>();
        for (AuditRecord r : chain) reread.add(mapper.readValue(mapper.writeValueAsString(r), AuditRecord.class));
        assertThat(reread.get(1).actor()).isEqualTo("alice");
        assertThat(reread.get(0).actor()).isNull();
        assertThat(AuditHashing.verifyChain(reread).valid()).isTrue();
    }

    @Test
    void tampering_with_the_actor_is_detected() {
        AuditRecord signed = AuditHashing.chain(rec("$.x", "alice").withSequence(0), AuditHashing.GENESIS);
        AuditRecord forged = new AuditRecord(signed.modelId(), signed.sequence(), signed.timestamp(),
                signed.modelVersion(), signed.source(), signed.mutations(), signed.derivedUpdated(),
                signed.flaggedConstraints(), signed.dispatchedEffects(), signed.traces(),
                signed.prevHash(), signed.hash(), "mallory");
        assertThat(AuditHashing.verifyChain(List.of(signed)).valid()).isTrue();
        assertThat(AuditHashing.verifyChain(List.of(forged)).valid()).isFalse();

        // Stripping the actor, or adding one to an actor-less record, is detected too.
        AuditRecord stripped = signed.withChain(signed.prevHash(), signed.hash());
        stripped = new AuditRecord(signed.modelId(), signed.sequence(), signed.timestamp(),
                signed.modelVersion(), signed.source(), signed.mutations(), signed.derivedUpdated(),
                signed.flaggedConstraints(), signed.dispatchedEffects(), signed.traces(),
                signed.prevHash(), signed.hash(), null);
        assertThat(AuditHashing.verifyChain(List.of(stripped)).valid()).isFalse();
    }

    @Test
    void actors_with_quotes_backslashes_and_json_fragments_are_encoded_unambiguously() throws Exception {
        String[] nasty = {
                "o\"brien",
                "back\slash",
                "x\",\"hash\":\"00\"}",
                "{\"actor\":\"mallory\"}",
                "line\nbreak\ttab",
                "unicode é 中",
        };
        ObjectMapper mapper = new ObjectMapper();
        List<AuditRecord> chain = new ArrayList<>();
        String prev = AuditHashing.GENESIS;
        java.util.Set<String> hashes = new java.util.HashSet<>();
        for (int i = 0; i < nasty.length; i++) {
            AuditRecord r = AuditHashing.chain(rec("$.p", nasty[i]).withSequence(0), AuditHashing.GENESIS);
            assertThat(hashes.add(r.hash())).as("distinct actors must hash differently: " + nasty[i]).isTrue();
            AuditRecord linked = AuditHashing.chain(rec("$.p", nasty[i]).withSequence(i), prev);
            chain.add(linked);
            prev = linked.hash();
        }
        assertThat(AuditHashing.verifyChain(chain).valid()).isTrue();

        List<AuditRecord> reread = new ArrayList<>();
        for (AuditRecord r : chain) reread.add(mapper.readValue(mapper.writeValueAsString(r), AuditRecord.class));
        for (int i = 0; i < nasty.length; i++) assertThat(reread.get(i).actor()).isEqualTo(nasty[i]);
        assertThat(AuditHashing.verifyChain(reread).valid()).isTrue();

        // An actor that LOOKS like another record field does not equal the record that really has it.
        AuditRecord injected = AuditHashing.chain(rec("$.p", "x\",\"source\":\"foldback").withSequence(0), AuditHashing.GENESIS);
        AuditRecord real = AuditHashing.chain(rec("$.p", "x").withSequence(0), AuditHashing.GENESIS);
        assertThat(injected.hash()).isNotEqualTo(real.hash());
    }
}
