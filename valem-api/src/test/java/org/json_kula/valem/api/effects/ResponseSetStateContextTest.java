package org.json_kula.valem.api.effects;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json_kula.valem.api.authz.EffectApprovalRegistry;
import org.json_kula.valem.api.reference.LocalModelRepository;
import org.json_kula.valem.core.model.ModelCoordinate;
import org.json_kula.valem.api.reference.ModelLink;
import org.json_kula.valem.api.reference.ModelResolver;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.llm.LlmClient;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code response.set} expressions of the llm, server and link executors are evaluated against the
 * model's current merged state (with {@code $response} still bound), like the timer's. The keyed
 * fold-back compare-and-swap still decides CURRENT / SUPERSEDED, so a stale result is discarded.
 */
class ResponseSetStateContextTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private ModelService service;
    private HttpServer stub;

    /** Runs once, inside the I/O step of the first call (llm / http / link), before it returns. */
    private volatile Runnable duringFirstCall = () -> { };
    private final AtomicInteger calls = new AtomicInteger();

    private String id;

    @BeforeEach
    void wire() throws Exception {
        id = "rs-" + System.nanoTime();
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        EffectMetrics metrics = new EffectMetrics(new SimpleMeterRegistry());

        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/r", exchange -> {
            String x = next();
            byte[] body = ("{ \"x\": \"" + x + "\" }").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();

        LlmClient llm = prompt -> "{ \"x\": \"" + next() + "\" }";
        HttpEffectExecutor http = new HttpEffectExecutor(service,
                new EgressGuard(true, true, 1_048_576, Set.of()), metrics);
        // Link repo: a read-link to model "src" whose getField returns first/second and runs the hook.
        LocalModelRepository local = new LocalModelRepository(service) {
            @Override
            public Optional<ModelLink> resolveLink(ModelCoordinate coord) {
                return super.resolveLink(coord).map(l -> new ModelLink() {
                    public ModelCoordinate coordinate() { return l.coordinate(); }
                    public MutationReply mutate(Map<String, JsonNode> pv) { return l.mutate(pv); }
                    public JsonNode getField(String path) { return TextNode.valueOf(next()); }
                });
            }
        };
        LinkEffectExecutor link = new LinkEffectExecutor(service, new ModelResolver(List.of(local)), metrics);
        LlmEffectExecutor llmExec = new LlmEffectExecutor(service, llm, metrics);
        TimerEffectExecutor timer = new TimerEffectExecutor(service, metrics);
        var approvals = new EffectApprovalRegistry(EffectApprovalRegistry.Mode.APPROVE, service);
        service.setEffectExecutor(new CompositeEffectExecutor(http, link, llmExec, timer, approvals, service));
        service.createModel(mapper.readValue(
                "{\"id\":\"src\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
    }

    @AfterEach
    void stop() { stub.stop(0); }

    /** Returns "first" on the first I/O call (after running the hook), "second" afterwards. */
    private String next() {
        int n = calls.incrementAndGet();
        if (n == 1) duringFirstCall.run();
        return n == 1 ? "first" : "second";
    }

    private static final String SET = """
            "response": { "set": {
              "$.out.from": "brief.key",
              "$.out.x": "$response.x",
              "$.out.missing": "nothing.here" } },
            "statusPath": "$.io.s"
            """;

    private String effect(String kind) {
        String shared = "\"id\": \"e\", \"trigger\": \"brief.key != null\", \"dedupeKey\": \"brief.key\",";
        return switch (kind) {
            case "llm" -> "{ " + shared + "\"executor\": \"llm\", \"prompt\": \"'go'\"," + SET + " }";
            case "server" -> "{ " + shared + "\"executor\": \"server\","
                    + " \"request\": { \"method\": \"GET\", \"url\": \"http://127.0.0.1:"
                    + stub.getAddress().getPort() + "/r\" }," + SET + " }";
            default -> "{ " + shared + "\"executor\": \"server\","
                    + " \"target\": { \"ref\": \"src\", \"read\": \"$.x\" },"
                    + SET.replace("$response.x", "$response") + " }";
        };
    }

    private void create(String kind) throws Exception {
        calls.set(0);
        duringFirstCall = () -> { };
        id = "rs-" + System.nanoTime();
        service.createModel(mapper.readValue(
                "{ \"id\": \"" + id + "\", \"version\": \"1.0.0\", \"schema\": {}, \"effects\": ["
                        + effect(kind) + "] }", ModelSpec.class));
    }

    private void set(String key) {
        service.mutate(id, Map.of("$.brief.key", TextNode.valueOf(key)));
    }

    private static final List<String> KINDS = List.of("llm", "server", "link");

    @Test
    void stateReferenceInResponseSetLandsStateValue_andResponseStillWorks() throws Exception {
        for (String kind : KINDS) {
            create(kind);
            set("k1");
            await(() -> "applied".equals(text("$.io.s.phase")));
            assertThat(text("$.out.from")).as(kind + " state ref").isEqualTo("k1");   // (a)
            assertThat(text("$.out.x")).as(kind + " $response").isEqualTo("first");   // (b)
        }
    }

    @Test
    void staleResultIsSupersededAndItsWritesDiscarded() throws Exception {
        for (String kind : KINDS) {
            create(kind);
            // The key changes while the first call is in flight: its result is stale.
            duringFirstCall = () -> set("k2");
            set("k1");
            await(() -> "second".equals(text("$.out.x")) && "applied".equals(text("$.io.s.phase")));
            assertThat(calls.get()).as(kind + " re-fired once").isEqualTo(2);
            assertThat(text("$.out.x")).as(kind).isEqualTo("second");   // "first" never won
            assertThat(text("$.out.from")).as(kind).isEqualTo("k2");
            assertThat(text("$.io.s.key")).as(kind).isEqualTo("k2");
        }
    }

    @Test
    void missingStateReferenceYieldsNullNotAnException() throws Exception {
        for (String kind : KINDS) {
            create(kind);
            set("k1");
            await(() -> "applied".equals(text("$.io.s.phase")));
            JsonNode v = service.getFieldValue(id, "$.out.missing");
            assertThat(v == null || v.isNull() || v.isMissingNode()).as(kind).isTrue();
        }
    }

    private String text(String path) {
        JsonNode v = service.getFieldValue(id, path);
        return v == null || v.isNull() || v.isMissingNode() ? null : v.asText();
    }

    private static void await(BooleanSupplier cond) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(8));
        while (Instant.now().isBefore(deadline)) {
            if (cond.getAsBoolean()) return;
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        throw new AssertionError("condition not met within timeout");
    }
}
