package org.json_kula.valem.service;

import java.util.Iterator;
import java.util.ServiceLoader;

/**
 * Pre-write policy seam. {@link ModelService} asks the hook before it applies a write and refuses the write
 * (nothing changes, nothing is audited) when the answer is a denial. The default allows everything.
 *
 * <p>Valem core does not authenticate or know any user: {@link WriteRequest#actor()} is an opaque string the
 * caller supplied. A hook decides from the request alone, and may read whatever it likes of the model's spec
 * extensions on its own.
 *
 * <p><b>Contract: fast, no I/O, no re-entry.</b> The hook runs <em>under the model's lock</em>, so it must be
 * fast and must not do I/O, block, or call back into {@link ModelService}. There is no time budget enforced: a
 * slow hook stalls every writer of the model (and, on a one-carrier host, the service). A write attempted from
 * inside a hook on the same thread is refused (fail closed). A policy keyed on a path should use
 * {@link WriteRequest#touches(String)} / {@link WriteRequest#leafPaths()}, not the raw ancestor paths. A hook that throws, or returns {@code null}, denies the write
 * (fail closed) with code {@value ModelService#HOOK_ERROR_CODE}. Implementations must be thread-safe.
 *
 * <p>Discovery: install one with {@link ModelService#setAuthorizationHook}, or ship a
 * {@code META-INF/services/org.json_kula.valem.service.AuthorizationHook} entry; the first one found is used when
 * none is set explicitly. See {@code docs/extending/actor-and-authorization.md}.
 */
@FunctionalInterface
public interface AuthorizationHook {

    AuthorizationDecision authorize(WriteRequest request);

    /** Allows everything (the default). */
    AuthorizationHook ALLOW_ALL = request -> AuthorizationDecision.allow();

    /** The first {@link AuthorizationHook} found by {@link ServiceLoader}, or {@link #ALLOW_ALL}. */
    static AuthorizationHook discover() {
        try {
            org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuthorizationHook.class);
            Iterator<AuthorizationHook> it = ServiceLoader.load(AuthorizationHook.class).iterator();
            if (it.hasNext()) {
                AuthorizationHook first = it.next();
                log.info("AuthorizationHook: {} (ServiceLoader provider)", first.getClass().getName());
                if (it.hasNext()) {
                    log.warn("Several AuthorizationHook ServiceLoader providers found; only the first ({}) is used. "
                            + "Ordering is classpath-dependent: ship exactly one.", first.getClass().getName());
                }
                return first;
            }
            log.info("AuthorizationHook: no ServiceLoader provider (allow-all unless a hook is installed explicitly)");
        } catch (java.util.ServiceConfigurationError e) {
            // A broken provider must not silently open the gate: fail closed.
            org.slf4j.LoggerFactory.getLogger(AuthorizationHook.class)
                    .error("AuthorizationHook provider failed to load; denying all writes", e);
            return request -> AuthorizationDecision.deny(ModelService.HOOK_ERROR_CODE,
                    "authorization hook could not be loaded");
        }
        return ALLOW_ALL;
    }
}
