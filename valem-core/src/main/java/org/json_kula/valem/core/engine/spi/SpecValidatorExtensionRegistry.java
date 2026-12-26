package org.json_kula.valem.core.engine.spi;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Process-wide registry of {@link SpecValidatorExtension}s, discovered with {@link ServiceLoader} from
 * the classpath (a {@code META-INF/services} entry adds one with no core edits). Mirrors {@link
 * EffectKindRegistry}: a single global instance keeps the SPI reachable from the static validation path.
 * With nothing registered the list is empty and validation is unchanged.
 */
public final class SpecValidatorExtensionRegistry {

    private static volatile SpecValidatorExtensionRegistry instance;

    private final List<SpecValidatorExtension> extensions;

    private SpecValidatorExtensionRegistry(List<SpecValidatorExtension> extensions) {
        this.extensions = List.copyOf(extensions);
    }

    /** The current registry, lazily discovered from the context classloader on first use. */
    public static SpecValidatorExtensionRegistry get() {
        SpecValidatorExtensionRegistry r = instance;
        if (r == null) {
            synchronized (SpecValidatorExtensionRegistry.class) {
                r = instance;
                if (r == null) {
                    r = build(null);
                    instance = r;
                }
            }
        }
        return r;
    }

    /** Re-discovers extensions from the current thread's context classloader. */
    public static synchronized void configure() {
        instance = build(null);
    }

    /** Test/embedding hook: re-discovers extensions from a specific classloader. */
    public static synchronized void configure(ClassLoader loader) {
        instance = build(loader);
    }

    /** Test/embedding hook: installs exactly these extensions, bypassing discovery. */
    public static synchronized void configure(Iterable<? extends SpecValidatorExtension> explicit) {
        List<SpecValidatorExtension> list = new ArrayList<>();
        for (SpecValidatorExtension e : explicit) if (e != null) list.add(e);
        instance = new SpecValidatorExtensionRegistry(list);
    }

    static SpecValidatorExtensionRegistry build(ClassLoader loader) {
        ServiceLoader<SpecValidatorExtension> sl = loader == null
                ? ServiceLoader.load(SpecValidatorExtension.class)
                : ServiceLoader.load(SpecValidatorExtension.class, loader);
        List<SpecValidatorExtension> found = new ArrayList<>();
        for (SpecValidatorExtension e : sl) found.add(e);
        return new SpecValidatorExtensionRegistry(found);
    }

    /** The registered extensions, in discovery order. */
    public List<SpecValidatorExtension> extensions() {
        return extensions;
    }
}
