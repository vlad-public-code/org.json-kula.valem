package org.json_kula.valem.core.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.json_kula.valem.core.engine.spi.SpecValidationContext;
import org.json_kula.valem.core.engine.spi.SpecValidatorExtension;
import org.json_kula.valem.core.engine.spi.SpecValidatorExtensionRegistry;
import org.json_kula.valem.core.graph.ModelSpecValidator.Severity;
import org.json_kula.valem.core.graph.ModelSpecValidator.ValidationError;
import org.json_kula.valem.core.model.ModelSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SpecValidatorExtensionTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static ModelSpec spec() throws Exception {
        return M.readValue("""
                {"id":"m","schema":{"type":"object","properties":{"a":{"type":"number"}}},
                 "marker":{"bad":true},"badExpr":"$$$("}""", ModelSpec.class);
    }

    @AfterEach
    void reset() {
        SpecValidatorExtensionRegistry.configure(List.<SpecValidatorExtension>of());
    }

    /** Fails when the marker section says bad:true; compile-checks badExpr through the context. */
    public static class MarkerExtension implements SpecValidatorExtension {
        @Override public java.util.Set<String> sections() { return java.util.Set.of("marker", "badExpr"); }
        @Override public List<ValidationError> validate(ModelSpec spec, SpecValidationContext ctx) {
            List<ValidationError> out = new ArrayList<>();
            var marker = spec.extensions().get("marker");
            if (marker != null && marker.path("bad").asBoolean()) {
                out.add(new ValidationError("marker.bad", "marker is bad", Severity.ERROR));
            }
            var expr = spec.extensions().get("badExpr");
            if (expr != null) {
                ctx.compileError(expr.asText()).ifPresent(
                        m -> out.add(new ValidationError("badExpr", m, Severity.ERROR)));
            }
            return out;
        }
    }

    @Test
    void unclaimed_top_level_key_is_reported_as_unknown() throws Exception {
        var result = ModelSpecValidator.validate(spec());
        assertThat(result.isValid()).isFalse();
        assertThat(result.findings()).extracting(ValidationError::location).contains("marker", "badExpr");
    }

    @Test
    void none_registered_changes_nothing() throws Exception {
        var result = ModelSpecValidator.validate(M.readValue(
                "{\"id\":\"m\",\"schema\":{\"type\":\"object\"}}", ModelSpec.class));
        assertThat(result.isValid()).isTrue();
        assertThat(result.findings()).isEmpty();
    }

    @Test
    void registered_extension_adds_errors_validate_returns() throws Exception {
        SpecValidatorExtensionRegistry.configure(List.of(new MarkerExtension()));
        var result = ModelSpecValidator.validate(spec());
        assertThat(result.isValid()).isFalse();
        assertThat(result.findings()).extracting(ValidationError::location)
                .contains("marker.bad", "badExpr");
    }

    @Test
    void extension_discovered_via_service_file_in_test_scoped_loader(@TempDir Path dir) throws Exception {
        Path svc = dir.resolve("META-INF/services");
        Files.createDirectories(svc);
        Files.writeString(svc.resolve(SpecValidatorExtension.class.getName()),
                MarkerExtension.class.getName() + "\n");
        try (URLClassLoader cl = new URLClassLoader(new URL[]{dir.toUri().toURL()},
                getClass().getClassLoader())) {
            SpecValidatorExtensionRegistry.configure(cl);
            assertThat(SpecValidatorExtensionRegistry.get().extensions()).hasSize(1);
            assertThat(ModelSpecValidator.validate(spec()).isValid()).isFalse();
        }
    }

    @Test
    void throwing_extension_yields_located_error_not_exception() throws Exception {
        SpecValidatorExtensionRegistry.configure(List.of(new SpecValidatorExtension() {
            @Override public String name() { return "boom"; }
            @Override public List<ValidationError> validate(ModelSpec s, SpecValidationContext ctx) {
                throw new IllegalStateException("kaboom");
            }
        }, new MarkerExtension()));
        var result = ModelSpecValidator.validate(spec());
        assertThat(result.findings()).anySatisfy(f -> {
            assertThat(f.location()).isEqualTo("extensions");
            assertThat(f.message()).contains("boom").contains("kaboom");
            assertThat(f.severity()).isEqualTo(Severity.ERROR);
        });
        assertThat(result.findings()).extracting(ValidationError::location).contains("marker.bad");
    }
}
