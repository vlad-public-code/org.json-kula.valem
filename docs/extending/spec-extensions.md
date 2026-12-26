---
title: Spec extensions
parent: Extending
nav_order: 5
description: "Carry your own top-level section in a model spec and validate it with a ServiceLoader plugin."
---

# Spec extensions
{: .no_toc }

Two small seams let a plugin add its own section to a model spec and have it checked, without changing the core.

## `ModelSpec.extensions`

Any top-level key the core does not know is kept, uninterpreted, in `ModelSpec.extensions()` (a name-to-JSON map,
insertion-ordered, immutable, never null) and written back at the top level when the spec is serialized. So a spec
round-trips through Jackson, every `with*` copier, `withExtensions(...)`, the persistence stores and `SpecEvolution`.

- Keys starting with `_` (for example `_name`, `_description` in example files) are authoring annotations: they are
  ignored, not captured, exactly as before extensions existed.
- `initialState` and `actions` are removed legacy keys and still fail loudly.
- A spec with no extension keys serializes byte-for-byte as before.
- Evolve a section with `SpecEvolution.upsertExtensions` (name to JSON, wholesale per name; a JSON `null` drops it)
  and `removeExtensions` (names). Names must not start with `_`. Changing an extension is a spec change but never
  touches the schema, so the stranded-data check is unaffected.

## `SpecValidatorExtension`

Implement `org.json_kula.valem.core.engine.spi.SpecValidatorExtension` and list it in
`META-INF/services/org.json_kula.valem.core.engine.spi.SpecValidatorExtension`. `ModelSpecValidator.validate` calls
every registered extension after its built-in checks and merges the returned errors. The `SpecValidationContext`
gives you the spec and `compileError(expr)` to compile-check a JSONata expression. Override `sections()` to claim the top-level keys you own: a captured key that no registered extension claims
is reported as an unknown-key error (so a typo like `derivatons` is still caught). An exception thrown by an
extension becomes an ERROR located at `extensions`; it never propagates. With none registered, validation is unchanged.

```java
public class RequireOwner implements SpecValidatorExtension {
    @Override public Set<String> sections() { return Set.of("ownership"); }
    @Override public List<ValidationError> validate(ModelSpec spec, SpecValidationContext ctx) {
        JsonNode section = spec.extensions().get("ownership");
        if (section == null || !section.hasNonNull("owner")) {
            return List.of(new ValidationError("ownership.owner", "owner is required", Severity.ERROR));
        }
        return List.of();
    }
}
```

For tests, install extensions without a services file: `SpecValidatorExtensionRegistry.configure(List.of(new RequireOwner()))`
(or `configure(ClassLoader)` to exercise real discovery). Reset with `configure(List.of())`.
