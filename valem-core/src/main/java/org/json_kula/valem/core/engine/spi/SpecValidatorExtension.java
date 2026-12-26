package org.json_kula.valem.core.engine.spi;

import org.json_kula.valem.core.graph.ModelSpecValidator.ValidationError;
import org.json_kula.valem.core.model.ModelSpec;

import java.util.List;

/**
 * Service-provider interface for validating spec content the core does not interpret, typically a
 * section carried in {@link ModelSpec#extensions()}. Implementations are discovered by {@link
 * SpecValidatorExtensionRegistry} through {@link java.util.ServiceLoader} and run <em>after</em> every
 * built-in check inside {@code ModelSpecValidator.validate}; their findings are merged into the result.
 *
 * <p>An implementation must be stateless and thread-safe. If it throws, the validator records a located
 * ERROR instead of propagating, so a faulty extension can never break validation of other models.
 */
public interface SpecValidatorExtension {

    /** Short stable name, used to locate the error when {@link #validate} throws. */
    default String name() {
        return getClass().getSimpleName();
    }

    /**
     * The top-level spec keys (extension sections) this extension owns. A key captured in {@link
     * ModelSpec#extensions()} that no registered extension claims is reported as a validation error,
     * so a typo such as {@code derivatons} is not silently accepted.
     */
    default java.util.Set<String> sections() {
        return java.util.Set.of();
    }

    /**
     * Validates {@code spec}.
     *
     * @return the findings (a {@link ValidationError} carries location, message and severity); null is
     *         treated as empty
     */
    List<ValidationError> validate(ModelSpec spec, SpecValidationContext ctx);
}
