package org.json_kula.valem.persistence.postgres;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.jdbc.core.JdbcTemplate;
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

/** The opaque actor survives the Postgres JSONB round trip (no schema change: the record is one JSONB document). */
class ActorRoundTripTest {
    private static final ObjectMapper    MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NF     = JsonNodeFactory.instance;
    private static EmbeddedPostgres pg;
    private static JdbcTemplate jdbc;
    private PostgresAuditStore auditStore;

    @BeforeAll
    static void start() throws Exception {
        pg   = EmbeddedPostgres.start();
        jdbc = new JdbcTemplate(pg.getPostgresDatabase());
        String ddl = new String(ActorRoundTripTest.class.getResourceAsStream("/db/migration/V1__init.sql").readAllBytes());
        for (String stmt : ddl.split(";")) {
            String trimmed = stmt.strip();
            if (!trimmed.isBlank()) jdbc.execute(trimmed);
        }
    }

    @AfterAll
    static void stop() throws Exception { if (pg != null) pg.close(); }

    @BeforeEach
    void setUp() {
        jdbc.execute("DELETE FROM ss_audit");
        auditStore = new PostgresAuditStore(jdbc, MAPPER);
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

    @Test
    void a_row_written_before_the_actor_field_existed_reads_back_with_a_null_actor() throws Exception {
        AuditRecord old = auditStore.append(rec("$.a", null));
        String json = jdbc.queryForObject("SELECT audit::text FROM ss_audit WHERE model_id = 'order'", String.class);
        assertThat(json).doesNotContain("actor");
        assertThat(auditStore.query(AuditQuery.all("order")).get(0).actor()).isNull();
        assertThat(old.actor()).isNull();
        assertThat(auditStore.verify("order").valid()).isTrue();
    }
}
