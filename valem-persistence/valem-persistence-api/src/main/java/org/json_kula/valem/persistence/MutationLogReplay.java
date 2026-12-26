package org.json_kula.valem.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.json_kula.valem.core.state.ModelState;
import org.json_kula.valem.core.state.PathConverter;
import org.json_kula.valem.core.state.Snapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes and reads the incremental mutation log: {@link #toPatch} turns a mutation map into the record that is stored, and
 * {@link #apply} applies such a patch (RFC 6902) onto a baseline {@code baseDoc} using the
 * same <b>create-as-you-go</b> semantics as the live {@link ModelState#setValue} write path.
 *
 * <p>This exists because the persisted mutation log records ordinary {@code add}/{@code remove} ops
 * produced from the mutation map (see {@link #toPatch}). A live mutation such
 * as {@code $.items[0].price = 5} auto-creates the intermediate {@code items} array and element
 * object, but a strict RFC 6902 {@code add} at {@code /items/0/price} <em>fails</em> when those
 * parents are absent from the baseline. The old per-store replay caught that failure and
 * <em>silently skipped the record</em> — quietly losing the mutation and letting reloaded state
 * diverge from what the user committed (audit stS2 / F-T5).
 *
 * <p>Replaying through this helper instead reconstructs the nested path exactly like the live write:
 * <ul>
 *   <li>{@code add} / {@code replace} → set the value, creating intermediate objects/arrays
 *       (a numeric segment creates/extends an array);</li>
 *   <li>{@code remove} → delete the leaf if present, otherwise a no-op. Only logs of older versions hold it, written
 *       for a {@code null}; an array element is therefore set to {@code null}, as the live write did, never cut out;</li>
 *   <li>any other op type (never emitted by Valem, so only seen on corruption) → logged and
 *       skipped, never thrown.</li>
 * </ul>
 *
 * <p>Older versions wrote {@code $.items[1].qty} as {@code /items[1]/qty}. No live path can address a key that is literally
 * named {@code items[1]}, so such a segment is read as {@code items}, {@code 1} and those edits are recovered.
 *
 * <p>The mutation log carries {@code baseDoc} changes only; derived/meta caches are recomputed by
 * {@code ModelRuntime} after a cold restart.
 */
public final class MutationLogReplay {

    private static final Logger log = LoggerFactory.getLogger(MutationLogReplay.class);

    private static final Pattern LEGACY_INDEX = Pattern.compile("([^\\[\\]]+)((?:\\[\\d+])+)");

    private MutationLogReplay() {}

    /**
     * The log record of one committed mutation map: an RFC 6902 {@code add} per path, in order. {@code add} covers create and
     * update here because {@link #apply} replays it with the semantics of the live write (an array element is replaced, not
     * inserted). A {@code null} is written as the value {@code null}, which is what the live document holds.
     */
    public static ArrayNode toPatch(Map<String, JsonNode> mutations) {
        ArrayNode patch = JsonNodeFactory.instance.arrayNode();
        for (Map.Entry<String, JsonNode> e : mutations.entrySet()) {
            StringBuilder pointer = new StringBuilder();
            for (String segment : PathConverter.toSegments(e.getKey())) {
                pointer.append('/').append(segment.replace("~", "~0").replace("/", "~1"));
            }
            patch.addObject().put("op", "add").put("path", pointer.toString())
                    .set("value", e.getValue() == null ? NullNode.instance : e.getValue());
        }
        return patch;
    }

    /** The state to replay a log onto when no baseline snapshot was ever stored for the model. */
    public static Snapshot emptyBaseline(String modelId) {
        return new Snapshot(modelId, "1.0.0", JsonNodeFactory.instance.objectNode(), Map.of(), Map.of());
    }

    /**
     * Applies every op in {@code patch} to {@code baseDoc} in order and returns {@code baseDoc}
     * (mutated in place). A {@code null} or non-array {@code patch} is a no-op.
     */
    public static ObjectNode apply(ObjectNode baseDoc, JsonNode patch) {
        if (baseDoc == null || patch == null || !patch.isArray()) return baseDoc;
        for (JsonNode op : patch) {
            String type = op.path("op").asText("");
            List<String> segments = splitLegacyIndexes(
                    PathConverter.segmentsFromPointer(op.path("path").asText("")));
            if (segments.isEmpty()) {
                if (!type.isEmpty()) {
                    log.warn("Skipping mutation-log op '{}' targeting the document root", type);
                }
                continue;
            }
            switch (type) {
                case "add", "replace" -> ModelState.applyAddOrReplace(baseDoc, segments, valueOf(op));
                case "remove" -> {
                    if (isExistingArrayElement(baseDoc, segments)) {
                        ModelState.applyAddOrReplace(baseDoc, segments, NullNode.instance);
                    } else {
                        ModelState.applyRemove(baseDoc, segments);
                    }
                }
                default -> log.warn("Skipping unsupported mutation-log op '{}' at {}",
                        type, op.path("path").asText());
            }
        }
        return baseDoc;
    }

    private static List<String> splitLegacyIndexes(List<String> segments) {
        if (segments.stream().noneMatch(s -> s.indexOf('[') > 0)) return segments;
        List<String> out = new ArrayList<>();
        for (String segment : segments) {
            Matcher m = LEGACY_INDEX.matcher(segment);
            if (!m.matches()) { out.add(segment); continue; }
            out.add(m.group(1));
            for (String index : m.group(2).substring(1, m.group(2).length() - 1).split("]\\[")) out.add(index);
        }
        return out;
    }

    private static boolean isExistingArrayElement(ObjectNode doc, List<String> segments) {
        JsonNode parent = doc;
        for (String s : segments.subList(0, segments.size() - 1)) parent = child(parent, s);
        return parent.isArray() && !child(parent, segments.getLast()).isMissingNode();
    }

    private static JsonNode child(JsonNode node, String segment) {
        if (!node.isArray()) return node.path(segment);
        try { return node.path(Integer.parseInt(segment)); } catch (NumberFormatException e) { return node.path(segment); }
    }

    private static JsonNode valueOf(JsonNode op) {
        JsonNode value = op.get("value");
        return value != null ? value : NullNode.instance;
    }
}
