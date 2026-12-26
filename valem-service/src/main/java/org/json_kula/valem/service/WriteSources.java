package org.json_kula.valem.service;

import java.util.Set;

/** The complete {@link WriteRequest#source()} vocabulary. See {@link WriteRequest}. */
public final class WriteSources {
    private WriteSources() {}

    public static final String CLIENT        = "client";
    public static final String PATCH         = "patch";
    public static final String FOLDBACK      = "foldback";
    public static final String INIT          = "init";
    public static final String RESTORE       = "restore";
    public static final String EVOLVE        = "evolve";
    public static final String DELETE        = "delete";
    public static final String EFFECT_STATUS = "effect-status";
    public static final String WATCH         = "watch";
    public static final String LINK          = "link";
    public static final String CARD          = "card";

    /** Sources that may be passed to {@code ModelService.mutate(id, values, actor, source, origin)}. */
    static final Set<String> MUTATE_SOURCES = Set.of(CLIENT, EFFECT_STATUS, WATCH, LINK, CARD);

    /** Sources {@code ModelService.previewAuthorization} answers for: all but those decided on a spec change. */
    static final Set<String> PREVIEW_SOURCES =
            Set.of(CLIENT, PATCH, FOLDBACK, RESTORE, DELETE, EFFECT_STATUS, WATCH, LINK, CARD);
}
