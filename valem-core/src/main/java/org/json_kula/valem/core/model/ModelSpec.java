package org.json_kula.valem.core.model;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The declarative model specification produced by an LLM and executed by the Valem runtime.
 * Deserialised from JSON; all collections are immutable after construction.
 *
 * <p><b>Extensions.</b> Any top-level key the core does not know is captured, verbatim, in
 * {@link #extensions()} (name to raw JSON, insertion-ordered) and written back at the top level on
 * serialization, so a spec round-trips sections owned by a {@link
 * org.json_kula.valem.core.engine.spi.SpecValidatorExtension} or another plugin. The core never interprets
 * them. Keys starting with {@code '_'} are reserved for authoring annotations (e.g. {@code _name},
 * {@code _description} in example files) and are ignored, not captured: that is what the engine did
 * before extensions existed, and it keeps comment keys out of persisted specs.
 */
public record ModelSpec(
        String id,
        String version,
        JsonNode schema,                          // standard JSON Schema (Draft 2020-12) document
        List<DerivationSpec>     derivations,
        List<MetaDerivationSpec> metaDerivations,
        List<ConstraintSpec>     constraints,
        List<TestCase>           tests,
        List<DefaultValueSpec>   defaultValues,    // default rules for newly-created containers (a $ rule seeds at creation)
        Map<String, JsonNode>    constants,        // named immutable values (any JSON type), bound as $const in expressions
        JsonNode                 viewDefinition,   // raw UI view definition; parsed by valem-view
        List<EffectSpec>         effects,          // effect requests emitted by the core, executed by a shell (server/caller)
        TemplateRef              template,         // optional: branch parent (authored); resolved + inlined at create/load
        List<LineageEntry>       lineage,          // read-only pinned ancestor chain (materializer-written)
        LibrarySpec              library,          // optional JSONata functions/values bound in every expression
        @JsonAnyGetter
        Map<String, JsonNode>    extensions        // unknown top-level sections, uninterpreted (never null)
) {
    /** Canonical constructor: normalises {@code extensions} to an immutable, insertion-ordered map. */
    public ModelSpec {
        extensions = extensions == null || extensions.isEmpty()
                ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(extensions));
    }

    /** Pre-extensions constructor: a spec with no extension sections. */
    public ModelSpec(String id, String version, JsonNode schema, List<DerivationSpec> derivations,
                     List<MetaDerivationSpec> metaDerivations, List<ConstraintSpec> constraints,
                     List<TestCase> tests, List<DefaultValueSpec> defaultValues,
                     Map<String, JsonNode> constants, JsonNode viewDefinition, List<EffectSpec> effects,
                     TemplateRef template, List<LineageEntry> lineage, LibrarySpec library) {
        this(id, version, schema, derivations, metaDerivations, constraints, tests, defaultValues,
                constants, viewDefinition, effects, template, lineage, library, Map.of());
    }

    /**
     * Pre-extensions factory: yields a spec with NO extension sections. Callers that rebuild a spec
     * from an existing one must use the overload below and pass {@code extensions} through.
     */
    public static ModelSpec of(String id, String version, JsonNode schema,
                               List<DerivationSpec> derivations, List<MetaDerivationSpec> metaDerivations,
                               List<ConstraintSpec> constraints, List<TestCase> tests,
                               List<DefaultValueSpec> defaultValues, Map<String, JsonNode> constants,
                               JsonNode viewDefinition, List<EffectSpec> effects, TemplateRef template,
                               List<LineageEntry> lineage, Map<String, JsonNode> initialState,
                               List<JsonNode> actions, LibrarySpec library) {
        return of(id, version, schema, derivations, metaDerivations, constraints, tests, defaultValues,
                constants, viewDefinition, effects, template, lineage, initialState, actions, library, null);
    }

    @JsonCreator
    public static ModelSpec of(
            @JsonProperty(value = "id",      required = true) String id,
            @JsonProperty("version")                           String version,
            @JsonProperty(value = "schema",  required = true) JsonNode schema,
            @JsonProperty("derivations")                       List<DerivationSpec>     derivations,
            @JsonProperty("metaDerivations")                   List<MetaDerivationSpec> metaDerivations,
            @JsonProperty("constraints")                       List<ConstraintSpec>     constraints,
            @JsonProperty("tests")                             List<TestCase>           tests,
            @JsonProperty("defaultValues")                     List<DefaultValueSpec>   defaultValues,
            @JsonProperty("constants")                         Map<String, JsonNode>    constants,
            @JsonProperty("viewDefinition")                    JsonNode                 viewDefinition,
            @JsonProperty("effects")                           List<EffectSpec>         effects,
            @JsonProperty("template")                          TemplateRef              template,
            @JsonProperty("lineage")                           List<LineageEntry>       lineage,
            // Removed: seeding is now a defaultValues rule with path "$". Accepted only to reject a
            // spec that still carries the legacy field, so the failure is explicit (not a silent drop).
            @JsonProperty("initialState")                      Map<String, JsonNode>    initialState,
            // Removed: actions are superseded by effects with executor "caller". Accepted (and rejected
            // when non-empty) so a legacy spec fails loudly with a migration pointer, and an empty
            // "actions": [] left in an old spec/fixture still deserializes.
            @JsonProperty("actions")                           List<JsonNode>           actions,
            @JsonProperty("library")                           LibrarySpec              library,
            // Every other top-level key lands here (Jackson creator any-setter); '_'-prefixed keys dropped.
            @JsonAnySetter Map<String, JsonNode> extensions
    ) {
        if (initialState != null && !initialState.isEmpty()) {
            throw new IllegalArgumentException(
                    "initialState has been removed; declare a defaultValues rule with path \"$\" "
                    + "whose expr returns the seed object instead.");
        }
        if (actions != null && !actions.isEmpty()) {
            throw new IllegalArgumentException(
                    "actions has been removed; declare an effect with executor \"caller\" "
                    + "(emit + payload) instead.");
        }
        return new ModelSpec(
                id,
                version != null ? version : "1.0.0",
                schema,
                derivations      != null ? List.copyOf(derivations)      : List.of(),
                metaDerivations  != null ? List.copyOf(metaDerivations)  : List.of(),
                constraints      != null ? List.copyOf(constraints)      : List.of(),
                tests            != null ? List.copyOf(tests)            : List.of(),
                defaultValues    != null ? List.copyOf(defaultValues)    : List.of(),
                constants        != null ? Map.copyOf(constants)         : Map.of(),
                viewDefinition,
                effects          != null ? List.copyOf(effects)          : List.of(),
                template,
                lineage          != null ? List.copyOf(lineage)          : List.of(),
                library,
                withoutAnnotationKeys(extensions)
        );
    }

    private static Map<String, JsonNode> withoutAnnotationKeys(Map<String, JsonNode> in) {
        if (in == null || in.isEmpty()) return Map.of();
        Map<String, JsonNode> out = new LinkedHashMap<>();
        in.forEach((k, v) -> { if (k != null && !k.startsWith("_")) out.put(k, v); });
        return out;
    }

    /** A copy of this spec carrying a different {@code id}; every other field is shared unchanged. */
    public ModelSpec withId(String newId) {
        return new ModelSpec(newId, version, schema, derivations, metaDerivations, constraints,
                tests, defaultValues, constants, viewDefinition, effects, template, lineage, library, extensions);
    }

    /** A copy of this spec carrying a different {@code library}; every other field is shared. */
    public ModelSpec withLibrary(LibrarySpec newLibrary) {
        return new ModelSpec(id, version, schema, derivations, metaDerivations, constraints,
                tests, defaultValues, constants, viewDefinition, effects, template, lineage, newLibrary, extensions);
    }

    /** A copy of this spec carrying different {@code effects}; every other field is shared unchanged. */
    public ModelSpec withEffects(List<EffectSpec> newEffects) {
        return new ModelSpec(id, version, schema, derivations, metaDerivations, constraints,
                tests, defaultValues, constants, viewDefinition,
                newEffects == null ? List.of() : List.copyOf(newEffects),
                template, lineage, library, extensions);
    }

    private static final java.util.Set<String> RESERVED_SECTION_NAMES = reservedSectionNames();

    private static java.util.Set<String> reservedSectionNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (var c : ModelSpec.class.getRecordComponents()) names.add(c.getName());
        names.remove("extensions");
        names.add("initialState");   // legacy keys, removed but still recognised by the creator
        names.add("actions");
        return java.util.Collections.unmodifiableSet(names);
    }

    /**
     * True when {@code name} is a built-in top-level spec key (derived from the record components,
     * plus the legacy {@code initialState}/{@code actions}); such a name can never be an extension
     * section, or serialization would emit a duplicate top-level key.
     */
    public static boolean isReservedSectionName(String name) {
        return RESERVED_SECTION_NAMES.contains(name);
    }

    /** Throws if any extension name collides with a built-in spec key. */
    public static void requireNoReservedNames(java.util.Collection<String> names) {
        for (String n : names) {
            if (isReservedSectionName(n)) {
                throw new IllegalArgumentException(
                        "extension section name '" + n + "' collides with a built-in ModelSpec key; "
                        + "choose a different name");
            }
        }
    }

    /** A copy of this spec carrying different {@code extensions}; every other field is shared unchanged. */
    public ModelSpec withExtensions(Map<String, JsonNode> newExtensions) {
        if (newExtensions != null) requireNoReservedNames(newExtensions.keySet());
        return new ModelSpec(id, version, schema, derivations, metaDerivations, constraints,
                tests, defaultValues, constants, viewDefinition, effects, template, lineage, library,
                newExtensions);
    }

    /** The library's layers in bind order, or an empty list when the spec declares no library. */
    public List<LibraryLayer> libraryLayers() {
        return library != null ? library.layers() : List.of();
    }
}

