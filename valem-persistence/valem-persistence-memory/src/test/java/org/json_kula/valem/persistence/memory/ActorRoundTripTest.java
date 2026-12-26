package org.json_kula.valem.persistence.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.json_kula.valem.core.engine.DerivationTrace;
import org.json_kula.valem.persistence.audit.AuditQuery;
import org.json_kula.valem.persistence.audit.AuditRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The opaque actor survives the store round trip; chains mixing actor-less and actor-bearing records verify. */
class ActorRoundTripTest {

    private static final ObjectMapper    MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF     = JsonNodeFactory.instance;


    private static AuditRecord rec(String path, String actor) {
        return AuditRecord.of("order", Instant.parse("2026-01-01T00:00:00Z"), "1.0.0", "client", actor,
                Map.of(path, NF.numberNode(1)), List.of("$.total"), List.of(), List.of(),
                List.of(DerivationTrace.ofDerivation("$.total", "a+b", List.of(path), NF.numberNode(3))));
    }

    @Test
    void actor_round_trips_through_the_store_and_a_mixed_chain_verifies() throws Exception {
        InMemoryAuditStore store = new InMemoryAuditStore();
        AuditRecord none  = store.append(rec("$.a", null));
        AuditRecord alice = store.append(rec("$.b", "alice"));
        AuditRecord bob   = store.append(rec("$.c", "bob"));
        assertThat(none.actor()).isNull();
        assertThat(alice.actor()).isEqualTo("alice");

        List<AuditRecord> all = store.query(AuditQuery.all("order"));   // newest first
        assertThat(all).extracting(AuditRecord::actor).containsExactly("bob", "alice", null);
        assertThat(all.get(0).hash()).isEqualTo(bob.hash());
        assertThat(store.verify("order").valid()).isTrue();
    }
}
