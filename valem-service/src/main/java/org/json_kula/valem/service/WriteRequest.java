package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.PathConverter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What an {@link AuthorizationHook} is asked to approve: one write, described without any model state.
 *
 * <p><b>Source vocabulary</b> (the complete set; see {@link WriteSources}):
 * <ul>
 *   <li>{@code client}: a caller's {@code mutate} (REST, MCP, console, Java API).</li>
 *   <li>{@code patch}: a caller's RFC 6902 patch.</li>
 *   <li>{@code restore}: a caller's snapshot restore (path {@code $}).</li>
 *   <li>{@code evolve}: a caller's spec evolution; {@link #specChange()} is set.</li>
 *   <li>{@code init}: model creation; {@link #specChange()} carries the new spec.</li>
 *   <li>{@code delete}: model deletion (no paths); asked before anything is removed.</li>
 *   <li>{@code foldback}: an effect result folded back (engine-originated, no actor; {@link #effectId()} names
 *       the effect).</li>
 *   <li>{@code effect-status}: effect bookkeeping, i.e. the {@code statusPath} phase writes (no actor;
 *       {@link #effectId()} names the effect where known).</li>
 *   <li>{@code watch}: a composition watch folding a watched value into its source model (no actor).</li>
 *   <li>{@code link}: an effect writing into <em>another</em> model through a model link (no actor;
 *       {@link #origin()} names the model whose effect performed the write).</li>
 *   <li>{@code card}: a stored-model-card write by the card runtime (no actor).</li>
 * </ul>
 * Engine-originated writes carry a {@code null} actor. Defaults seeded by the schema and derived values are
 * <em>engine consequences</em> of an allowed write, not actor writes: they never reach the hook.
 *
 * @param modelId    the target model
 * @param actor      the opaque caller identity, or {@code null} (no actor given, or an engine-originated write)
 * @param source     how the write originates (see the vocabulary above)
 * @param paths      canonical addresses ({@code $.a.b[0]}) the write touches, in write order; may be empty
 *                   (for example {@code init}, {@code delete}, or an {@code evolve} with no backfill). These are
 *                   the paths as written, so a container write shows the container path; use
 *                   {@link #leafPaths()} / {@link #touches(String)} to see through it
 * @param values     the value written at each of {@code paths} (a JSON null value means "remove"); a copy, so
 *                   a hook cannot alter the real write
 * @param origin     for a {@code link} write, the id of the model whose effect performed it; {@code null}
 *                   otherwise. The originating client's actor is NOT propagated: a policy for {@code link}
 *                   writes must be explicit about {@code origin}
 * @param specChange for {@code evolve} (before and after) and {@code init} (before is null), the spec change
 *                   being made; {@code null} for every other source
 * @param effectId   for {@code foldback} and (where the writer knows it) {@code effect-status}, the id of the
 *                   effect that performs the write; {@code null} for every other source. It is what lets a
 *                   policy allow a guarded path to be folded back by effect {@code a} but not by effect
 *                   {@code b} of the same model. Set by the engine, never by a caller.
 */
public record WriteRequest(String modelId, String actor, String source,
                           List<String> paths, Map<String, JsonNode> values,
                           String origin, SpecChange specChange, String effectId) {

    /**
     * A spec change. The hook sees the full specs, so a policy can compare constraints, derivations, effects
     * or extension sections ({@code before.constraints()} vs {@code after.constraints()}, ...).
     *
     * @param before the spec in force, or {@code null} for {@code init}
     * @param after  the spec that would be in force after the write
     */
    public record SpecChange(ModelSpec before, ModelSpec after) {}

    public WriteRequest {
        paths  = paths  == null ? List.of() : List.copyOf(paths);
        values = values == null ? Map.of()  : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(values));
    }

    /** As the full constructor with no {@code effectId}. */
    public WriteRequest(String modelId, String actor, String source,
                        List<String> paths, Map<String, JsonNode> values,
                        String origin, SpecChange specChange) {
        this(modelId, actor, source, paths, values, origin, specChange, null);
    }

    /** As the full constructor with no {@code origin}, no {@code specChange} and no {@code effectId}. */
    public WriteRequest(String modelId, String actor, String source,
                        List<String> paths, Map<String, JsonNode> values) {
        this(modelId, actor, source, paths, values, null, null, null);
    }

    /**
     * Every leaf address this write assigns: object and array values are expanded ({@code $.order = {status:
     * "x"}} gives {@code $.order.status}; a {@code $} root write gives the top-level leaves). A scalar, a JSON
     * null (removal), or an empty object/array is its own leaf (the container path itself).
     */
    public List<String> leafPaths() {
        List<String> out = new ArrayList<>();
        for (String p : paths) expand(p, values.get(p), out);
        return List.copyOf(out);
    }

    private static void expand(String path, JsonNode v, List<String> out) {
        if (v == null || v.isNull() || v.isMissingNode()) { out.add(path); return; }
        if (v.isObject()) {
            if (v.isEmpty()) { out.add(path); return; }
            v.fields().forEachRemaining(e -> expand(path + "." + e.getKey(), e.getValue(), out));
        } else if (v.isArray()) {
            if (v.isEmpty()) { out.add(path); return; }
            for (int i = 0; i < v.size(); i++) expand(path + "[" + i + "]", v.get(i), out);
        } else {
            out.add(path);
        }
    }

    /**
     * True when this write could change the value at {@code pathPrefix} or anything beneath it. Conservative:
     * a write to an ANCESTOR (including a {@code $} root write, a replaced container, or a patch's
     * array-parent rewrite) counts, because it replaces what lies below; so does a leaf at or under the prefix
     * inside a container value. A policy keyed on {@code $.order.status} therefore cannot be bypassed by
     * writing {@code $.order} or {@code $}.
     */
    public boolean touches(String pathPrefix) {
        String p = PathConverter.toCanonicalAddress(pathPrefix);
        for (String w : paths) {
            if (isSelfOrAncestor(w, p)) return true;
        }
        for (String leaf : leafPaths()) {
            if (isSelfOrAncestor(p, leaf)) return true;
        }
        return false;
    }

    /** True when {@code a} equals {@code b} or is a path-segment ancestor of it. */
    private static boolean isSelfOrAncestor(String a, String b) {
        if (a.equals(b) || a.equals("$")) return true;
        if (!b.startsWith(a) || b.length() == a.length()) return false;
        char c = b.charAt(a.length());
        return c == '.' || c == '[';
    }
}
