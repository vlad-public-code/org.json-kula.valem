package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.cli.RemoteModelOperations;
import org.json_kula.valem.cli.RemoteOperationException;
import org.json_kula.valem.client.ValemClient;
import org.json_kula.valem.core.engine.DerivationTrace;
import org.json_kula.valem.core.graph.SpecEvolution;
import org.json_kula.valem.core.model.BlobRef;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.json_kula.valem.service.ModelInfo;
import org.json_kula.valem.service.ModelOperations;
import org.json_kula.valem.service.ModelService;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The {@code remote_with_browser} mode's {@link ModelOperations} facade: pairs with a hosted
 * sandbox's browser session over the device-flow handshake, then routes every
 * live-registry operation to that <b>shared session</b> over REST with {@code X-Session-Token} auth —
 * the MCP is, from the server's point of view, just another sandbox client.
 *
 * <h2>Id namespacing</h2>
 * <p>The sandbox scopes every model id to the session's namespace ({@code <namespaceId>__<userModelId>}
 * — see the sandbox's {@code SandboxModelId}). This facade keeps that transparent to the agent exactly
 * as embedded/plain-remote mode are: {@link #createModel} sends the agent's plain id as-is (the server
 * namespaces it), and every other id-taking method translates the agent's plain id to the namespaced
 * form before the call ({@link #toServer}) and translates any id the server hands back to the plain
 * form the agent used ({@link #fromServer}) — so the agent never has to think about namespacing, and
 * {@code get_state}/{@code explain}/{@code evolve_spec}/etc. all "just work" with the id
 * {@code create_model} was given, mirroring the sandbox browser's own {@code SessionService}.
 *
 * <h2>Before pairing</h2>
 * <p>Every model operation throws {@link IllegalStateException} until {@link #pairBrowser()} completes
 * successfully — there is no session to operate on yet. The pure authoring tools
 * ({@code validate_spec}, {@code eval_expression}, {@code test_spec}, {@code dry_run}) never reach this
 * class in any mode (see {@code ToolRegistry}), so they work before, during, and after pairing.
 */
final class SandboxSessionModelOperations implements ModelOperations, BrowserPairable,
        org.json_kula.valem.service.ChangeSubscribable {

    /** How long one {@code pair_browser} call blocks waiting for the developer to approve. */
    private static final Duration POLL_BUDGET = Duration.ofSeconds(60);

    private final String baseUrl;
    private final ObjectMapper mapper;

    /**
     * Follows redirects, unlike {@link HttpClient#newHttpClient()}'s {@code Redirect.NEVER} default.
     * A hosted sandbox that moves to a new domain answers with a permanent redirect — Render issues
     * {@code 308} for a POST, preserving method and body — and without this every pairing attempt
     * against the old URL failed as an opaque non-2xx instead of simply landing on the new host.
     */
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    // null until paired; a volatile single-assignment publish is enough (set once, read many).
    private volatile RemoteModelOperations delegate;
    private volatile String namespaceId;
    private volatile PendingPairing pending;

    private record PendingPairing(String pairCode, String deviceSecret, String userCode,
                                  String verificationUri, String verificationUriComplete,
                                  Instant expiresAt, int intervalSec) {

        /**
         * The link to put in front of the developer: the one-link form when the host offers it (RFC
         * 8628 {@code verification_uri_complete} — nothing to type), otherwise the plain one.
         */
        String bestUri() {
            return verificationUriComplete != null && !verificationUriComplete.isBlank()
                    ? verificationUriComplete : verificationUri;
        }
    }

    // Exactly three outcomes — the factories keep an impossible paired-and-failed state
    // unconstructible (mirrors PairResult's style).
    private record PollOutcome(boolean paired, boolean failed,
                               String sessionToken, String namespaceId, String error) {
        static PollOutcome paired(String sessionToken, String namespaceId) {
            return new PollOutcome(true, false, sessionToken, namespaceId, null);
        }
        static PollOutcome pending() {
            return new PollOutcome(false, false, null, null, "authorization_pending");
        }
        static PollOutcome failed(String error) {
            return new PollOutcome(false, true, null, null, error);
        }
    }

    private final Duration pollBudget;

    /**
     * Serialises concurrent {@code pair_browser} calls on one facade so two of them cannot mint
     * competing pairings.
     *
     * <p>Deliberately a {@link ReentrantLock} and not {@code synchronized}. This method blocks for the
     * whole poll budget — on {@link HttpClient#send} and on {@link Thread#sleep} — and a host may run it
     * on a <b>virtual thread</b> (the sandbox's own {@code /mcp} endpoint does: Spring Boot with
     * {@code spring.threads.virtual.enabled=true} hands every request to one). Through Java 21 a virtual
     * thread that blocks while holding a <i>monitor</i> cannot unmount, so it <b>pins its carrier</b> for
     * the entire wait. On a small host where the scheduler's parallelism is 1 — a container limited to a
     * fraction of a CPU reports one processor — that one pinned carrier stalls every other request in the
     * JVM, and the hosted endpoint's calls run back through this same server over loopback, so pairing
     * then waits on a request that can never be scheduled: a self-deadlock that outlasts the poll budget
     * and takes the whole service down with it (a platform health check starts failing and the instance
     * is restarted). A {@code ReentrantLock} holds the same mutual exclusion while letting the virtual
     * thread unmount at each blocking point, keeping the carrier free to serve those loopback calls.
     */
    private final ReentrantLock pairLock = new ReentrantLock();

    SandboxSessionModelOperations(String baseUrl, ObjectMapper mapper) {
        this(baseUrl, mapper, POLL_BUDGET);
    }

    /** Test-only seam: a shorter poll budget so pairing tests don't have to wait a full minute. */
    SandboxSessionModelOperations(String baseUrl, ObjectMapper mapper, Duration pollBudget) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.mapper  = mapper;
        this.pollBudget = pollBudget;
    }

    // ── Pairing ───────────────────────────────────────────────────────────────

    @Override
    public PairResult pairBrowser() {
        return pairBrowser(ProgressHandle.NONE);
    }

    @Override
    public PairResult pairBrowser(ProgressHandle progress) {
        pairLock.lock();
        try {
            return pairBrowserLocked(progress);
        } finally {
            pairLock.unlock();
        }
    }

    private PairResult pairBrowserLocked(ProgressHandle progress) {
        if (delegate != null) return PairResult.alreadyPaired(namespaceId);

        PendingPairing p = pending;
        if (p == null || Instant.now().isAfter(p.expiresAt())) {
            p = mint();
            pending = p;
        }

        Instant start    = Instant.now();
        Instant deadline = minInstant(start.plus(pollBudget), p.expiresAt());
        long    budgetSec = Math.max(1, Duration.between(start, deadline).toSeconds());
        while (true) {
            // Poll first, sleep after: on the documented "call again once approved" resume path the
            // approval has usually already happened. In the async server path this runs on a worker
            // thread, so the read loop stays free to receive notifications/cancelled (§3.2).
            PollOutcome outcome = poll(p.pairCode(), p.deviceSecret());
            if (outcome.paired()) {
                ValemClient client = new ValemClient(baseUrl, outcome.sessionToken(), "X-Session-Token");
                this.delegate = new RemoteModelOperations(client, mapper);
                this.namespaceId = outcome.namespaceId();
                this.pending = null;
                return PairResult.paired(namespaceId);
            }
            if (outcome.failed()) {
                this.pending = null;
                throw new IllegalStateException(
                        "Pairing failed (" + outcome.error() + ") — call pair_browser again for a fresh link.");
            }
            // authorization_pending. Hand the verification link to the developer out-of-band via URL-mode
            // elicitation when the client supports it (the handle dedupes, so this fires at most once).
            progress.elicitUrl(p.bestUri(),
                    "Open this link in your browser and click Approve to pair this agent with your "
                    + "Valem sandbox session. The confirmation code shown there should read "
                    + p.userCode() + ".");
            // keep polling until the local budget/TTL lapses or the client cancels.
            if (progress.cancelled() || !Instant.now().isBefore(deadline)) break;
            long elapsed = Math.min(budgetSec, Duration.between(start, Instant.now()).toSeconds());
            progress.report(elapsed, (double) budgetSec,
                    "Waiting for browser approval (" + elapsed + "/" + budgetSec + "s)");
            if (!sleepChecking(Math.max(1, p.intervalSec()) * 1000L, progress)) break;   // cancelled
        }
        long remaining = Math.max(0, Duration.between(Instant.now(), p.expiresAt()).toSeconds());
        return PairResult.pending(p.verificationUri(), p.verificationUriComplete(),
                p.userCode(), remaining);
    }

    /**
     * Sleeps up to {@code millis}, in short slices, aborting early (returning {@code false}) if the
     * request is cancelled meanwhile — so cancellation is honoured within a fraction of a second rather
     * than only at the next poll boundary.
     */
    private static boolean sleepChecking(long millis, ProgressHandle progress) {
        long slice = 250;
        long slept = 0;
        while (slept < millis) {
            if (progress.cancelled()) return false;
            sleep(Math.min(slice, millis - slept));
            slept += slice;
        }
        return !progress.cancelled();
    }

    private PendingPairing mint() {
        JsonNode resp = postJson("/sandbox/pair", null);
        return new PendingPairing(
                text(resp, "pairCode"), text(resp, "deviceSecret"), text(resp, "userCode"),
                text(resp, "verificationUri"), text(resp, "verificationUriComplete"),
                Instant.now().plusSeconds(resp.path("expiresInSec").asLong(600)),
                resp.path("intervalSec").asInt(3));
    }

    private PollOutcome poll(String pairCode, String deviceSecret) {
        ObjectNode body = mapper.createObjectNode();
        body.put("pairCode", pairCode);
        body.put("deviceSecret", deviceSecret);
        HttpResponse<String> res = rawPost("/sandbox/pair/token", body);
        if (res.statusCode() == 200) {
            JsonNode json = readTree(res.body());
            return PollOutcome.paired(text(json, "sessionToken"), text(json, "namespaceId"));
        }
        if (res.statusCode() == 409) {
            return PollOutcome.pending();
        }
        String error = "pairing_failed";
        try { error = readTree(res.body()).path("error").asText(error); } catch (RuntimeException ignored) { /* keep default */ }
        return PollOutcome.failed(error);
    }

    // ── ModelOperations: id-translating delegation ───────────────────────────

    @Override
    public void createModel(ModelSpec spec) {
        requireDelegate().createModel(spec); // server namespaces the plain id from the body itself
    }

    @Override
    public ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations) {
        return requireDelegate().mutate(toServer(id), mutations);
    }

    @Override
    public ModelService.MutationOutcome patchMutate(String id, JsonNode patchDoc) {
        return requireDelegate().patchMutate(toServer(id), patchDoc);
    }

    @Override
    public ModelService.MutationOutcome mutate(String id, Map<String, JsonNode> mutations, String actor) {
        return requireDelegate().mutate(toServer(id), mutations, actor);
    }

    @Override
    public ModelService.MutationOutcome patchMutate(String id, JsonNode patchDoc, String actor) {
        return requireDelegate().patchMutate(toServer(id), patchDoc, actor);
    }

    @Override
    public void createModel(ModelSpec spec, String actor) {
        requireDelegate().createModel(spec, actor);
    }

    @Override
    public void restore(String id, Snapshot snapshot, String actor) {
        Snapshot translated = new Snapshot(toServer(snapshot.modelId()), snapshot.modelVersion(),
                snapshot.baseDoc(), snapshot.derivedCache(), snapshot.metaCache());
        requireDelegate().restore(toServer(id), translated, actor);
    }

    @Override
    public ModelSpec evolveSpec(String id, SpecEvolution evolution, String actor) {
        return withTranslatedId(requireDelegate().evolveSpec(toServer(id), evolution, actor));
    }

    @Override
    public void deleteModel(String id, String actor) {
        requireDelegate().deleteModel(toServer(id), actor);
    }

    @Override
    public List<String> listModels() {
        List<String> all = requireDelegate().listModels();
        String ns = namespaceId;
        if (ns == null) return all;
        String prefix = ns + "__";
        // Scope the agent's view to this paired session's own models, mirroring the browser's library
        // (the server's list endpoint is not itself session-scoped).
        return all.stream().filter(i -> i.startsWith(prefix)).map(this::fromServer).toList();
    }

    @Override
    public ModelSpec getSpec(String id) {
        return withTranslatedId(requireDelegate().getSpec(toServer(id)));
    }

    @Override
    public ModelInfo getInfo(String id) {
        ModelInfo info = requireDelegate().getInfo(toServer(id));
        return new ModelInfo(fromServer(info.id()), info.version(), info.derivationCount(),
                info.metaDerivationCount(), info.constraintCount(), info.effectCount());
    }

    @Override
    public com.fasterxml.jackson.databind.node.ObjectNode getState(String id, Instant at) {
        return requireDelegate().getState(toServer(id), at);
    }

    @Override
    public JsonNode getFieldValue(String id, String path) {
        return requireDelegate().getFieldValue(toServer(id), path);
    }

    @Override
    public List<String> getHistory(String id) {
        return requireDelegate().getHistory(toServer(id));
    }

    @Override
    public com.fasterxml.jackson.databind.node.ObjectNode getEffectiveSchema(String id, String path) {
        return requireDelegate().getEffectiveSchema(toServer(id), path);
    }

    @Override
    public List<DerivationTrace> explain(String id, String path) {
        return requireDelegate().explain(toServer(id), path);
    }

    @Override
    public org.json_kula.valem.core.graph.ModelGraph graph(String id) {
        return requireDelegate().graph(toServer(id));
    }

    @Override
    public List<org.json_kula.valem.core.engine.ConstraintEvaluator.Violation> currentFlags(String id) {
        return requireDelegate().currentFlags(toServer(id));
    }

    @Override
    public JsonNode getAudit(String id, String pathPrefix, Instant from, Instant to, int limit) {
        JsonNode audit = requireDelegate().getAudit(toServer(id), pathPrefix, from, to, limit);
        // Translate each record's namespaced modelId back to the plain id the agent used.
        if (audit != null && audit.isArray()) {
            for (JsonNode rec : audit) {
                if (rec.isObject() && rec.has("modelId")) {
                    ((ObjectNode) rec).put("modelId", fromServer(rec.path("modelId").asText()));
                }
            }
        }
        return audit;
    }

    @Override
    public JsonNode verifyAudit(String id) {
        return requireDelegate().verifyAudit(toServer(id));
    }

    @Override
    public AutoCloseable subscribeChanges(String modelId, java.util.function.Consumer<String> onChange) {
        // The paired delegate (RemoteModelOperations over the sandbox session) is ChangeSubscribable;
        // subscribe with the server-namespaced id and translate the changed id back for the agent.
        org.json_kula.valem.service.ChangeSubscribable subscribable =
                (org.json_kula.valem.service.ChangeSubscribable) requireDelegate();
        return subscribable.subscribeChanges(toServer(modelId), changedId -> onChange.accept(fromServer(changedId)));
    }

    @Override
    public Snapshot snapshot(String id) {
        Snapshot s = requireDelegate().snapshot(toServer(id));
        return new Snapshot(fromServer(s.modelId()), s.modelVersion(), s.baseDoc(), s.derivedCache(), s.metaCache());
    }

    @Override
    public void restore(String id, Snapshot snapshot) {
        Snapshot translated = new Snapshot(toServer(snapshot.modelId()), snapshot.modelVersion(),
                snapshot.baseDoc(), snapshot.derivedCache(), snapshot.metaCache());
        requireDelegate().restore(toServer(id), translated);
    }

    @Override
    public ModelSpec evolveSpec(String id, SpecEvolution evolution) {
        return withTranslatedId(requireDelegate().evolveSpec(toServer(id), evolution));
    }

    @Override
    public JsonNode getView(String id, String viewId) {
        return requireDelegate().getView(toServer(id), viewId);
    }

    @Override
    public JsonNode getLibrary(String id) {
        return requireDelegate().getLibrary(toServer(id));
    }

    @Override
    public void deleteModel(String id) {
        requireDelegate().deleteModel(toServer(id));
    }

    @Override
    public BlobRef uploadBlob(InputStream data, String mediaType) throws IOException {
        return requireDelegate().uploadBlob(data, mediaType);
    }

    @Override
    public InputStream downloadBlob(String blobId) throws IOException {
        return requireDelegate().downloadBlob(blobId);
    }

    @Override
    public InputStream getBlobForModel(String modelId, String blobId) throws IOException {
        return requireDelegate().getBlobForModel(toServer(modelId), blobId);
    }

    // ── Id namespacing helpers ────────────────────────────────────────────────

    private RemoteModelOperations requireDelegate() {
        RemoteModelOperations d = delegate;
        if (d == null) {
            throw new IllegalStateException(
                    "Not paired with a browser session yet — call pair_browser and have the developer "
                    + "open the link and approve it first.");
        }
        return d;
    }

    private String toServer(String id) {
        String ns = namespaceId;
        if (ns == null || id == null) return id;
        String prefix = ns + "__";
        return id.startsWith(prefix) ? id : prefix + id;
    }

    private String fromServer(String id) {
        String ns = namespaceId;
        if (ns == null || id == null) return id;
        String prefix = ns + "__";
        return id.startsWith(prefix) ? id.substring(prefix.length()) : id;
    }

    private ModelSpec withTranslatedId(ModelSpec spec) {
        // withId copies every other component, so a new spec section cannot be dropped here by omission.
        return spec.withId(fromServer(spec.id()));
    }

    // ── Raw HTTP for the pre-session pairing endpoints (no ValemClient yet) ──

    private HttpResponse<String> rawPost(String path, JsonNode body) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RemoteOperationException(0, "Pairing request failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RemoteOperationException(0, "Pairing request interrupted");
        }
    }

    private JsonNode postJson(String path, JsonNode body) {
        HttpResponse<String> res = rawPost(path, body);
        if (res.statusCode() / 100 != 2) throw new RemoteOperationException(res.statusCode(), describe(res));
        return readTree(res.body());
    }

    /**
     * A short, actionable description of a failed pairing response.
     *
     * <p>The body is never passed through verbatim: a failure at this layer usually comes from an
     * edge proxy rather than the sandbox, and those answer with a full HTML error page. Handing that
     * to an agent buries the one useful fact — the status — under a screenful of markup, so the body
     * is only included when it is small and not HTML.
     */
    private static String describe(HttpResponse<String> res) {
        int status = res.statusCode();
        if (status / 100 == 3) {
            String location = res.headers().firstValue("location").orElse("(no Location header)");
            return "the sandbox has moved: HTTP " + status + " redirects to " + location
                    + ". Point the MCP server's --url at that host.";
        }
        String hint = switch (status / 100) {
            case 5 -> "the sandbox is unreachable or still waking up; retry shortly";
            case 4 -> "the sandbox rejected the pairing request";
            default -> "unexpected pairing response";
        };
        String body = res.body() == null ? "" : res.body().strip();
        boolean isHtml = body.regionMatches(true, 0, "<", 0, 1) || body.toLowerCase().contains("<html");
        if (body.isEmpty() || isHtml || body.length() > 500) {
            return "HTTP " + status + " — " + hint + ".";
        }
        return "HTTP " + status + " — " + hint + ": " + body;
    }

    private JsonNode readTree(String s) {
        try {
            return mapper.readTree(s);
        } catch (Exception e) {
            throw new RemoteOperationException(0, "Malformed pairing response: " + e.getMessage());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null ? null : v.asText();
    }

    private static Instant minInstant(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
