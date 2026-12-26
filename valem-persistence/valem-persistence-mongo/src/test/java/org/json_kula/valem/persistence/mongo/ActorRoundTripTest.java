package org.json_kula.valem.persistence.mongo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import java.net.InetSocketAddress;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.json_kula.valem.core.engine.DerivationTrace;
import org.json_kula.valem.persistence.audit.AuditQuery;
import org.json_kula.valem.persistence.audit.AuditRecord;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The opaque actor survives the Mongo round trip (the record is stored as one JSON string, so no schema change). */
class ActorRoundTripTest {
    private static final ObjectMapper    MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF     = JsonNodeFactory.instance;
    private static MongoServer mongoServer;
    private static MongoClient client;
    private static MongoDatabase db;
    private MongoAuditStore auditStore;

    @BeforeAll
    static void start() {
        mongoServer = new MongoServer(new MemoryBackend());
        InetSocketAddress addr = mongoServer.bind();
        client = MongoClients.create("mongodb://localhost:" + addr.getPort());
        db     = client.getDatabase("valem_actor_test");
    }

    @AfterAll
    static void stop() { client.close(); mongoServer.shutdownNow(); }

    @BeforeEach
    void setUp() {
        db.getCollection("ss_audit").drop();
        auditStore = new MongoAuditStore(db, MAPPER);
    }

    private static AuditRecord rec(String path, String actor) {
        return AuditRecord.of("order", Instant.parse("2026-01-01T00:00:00Z"), "1.0.0", "client", actor,
                Map.of(path, NF.numberNode(1)), List.of("$.total"), List.of(), List.of(),
                List.of(DerivationTrace.ofDerivation("$.total", "a+b", List.of(path), NF.numberNode(3))));
    }

    @Test
    void actor_round_trips_through_the_store_and_a_mixed_chain_verifies() throws Exception {
        AuditRecord none  = auditStore.append(rec("$.a", null));
        AuditRecord alice = auditStore.append(rec("$.b", "alice"));
        AuditRecord bob   = auditStore.append(rec("$.c", "bob"));
        assertThat(none.actor()).isNull();
        assertThat(alice.actor()).isEqualTo("alice");

        List<AuditRecord> all = auditStore.query(AuditQuery.all("order"));   // newest first
        assertThat(all).extracting(AuditRecord::actor).containsExactly("bob", "alice", null);
        assertThat(all.get(0).hash()).isEqualTo(bob.hash());
        assertThat(auditStore.verify("order").valid()).isTrue();
    }
}
