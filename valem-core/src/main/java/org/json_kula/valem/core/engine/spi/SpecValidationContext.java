package org.json_kula.valem.core.engine.spi;

import org.json_kula.valem.core.model.ModelSpec;

import java.util.Optional;

/**
 * What a {@link SpecValidatorExtension} may use while validating: the spec under validation and the
 * validator's own primitives, so an extension checks consistently without depending on its internals.
 */
public interface SpecValidationContext {

    /** The spec being validated. */
    ModelSpec spec();

    /**
     * Compile-checks a JSONata expression with the validator's expression cache.
     *
     * @return the failure message, or empty when the expression compiles
     */
    Optional<String> compileError(String expr);
}
