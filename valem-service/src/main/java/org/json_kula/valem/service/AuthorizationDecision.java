package org.json_kula.valem.service;

/**
 * The verdict of an {@link AuthorizationHook}: allow, or deny with a structured {@link Reason}.
 *
 * @param allowed whether the write may proceed
 * @param reason  why it was refused; {@code null} when allowed, never null when denied
 */
public record AuthorizationDecision(boolean allowed, Reason reason) {

    /**
     * Structured denial reason.
     *
     * @param code    short machine-readable code (for example {@code "forbidden"}); never blank
     * @param message human-readable explanation, safe to show to the caller
     * @param path    the canonical address that was refused, or {@code null} when the denial is not about one path
     */
    public record Reason(String code, String message, String path) {
        public Reason {
            if (code == null || code.isBlank()) code = "forbidden";
            if (message == null) message = "";
        }
    }

    private static final AuthorizationDecision ALLOW = new AuthorizationDecision(true, null);

    public AuthorizationDecision {
        if (!allowed && reason == null) reason = new Reason("forbidden", "", null);
        if (allowed) reason = null;
    }

    public static AuthorizationDecision allow() { return ALLOW; }

    public static AuthorizationDecision deny(String code, String message) {
        return new AuthorizationDecision(false, new Reason(code, message, null));
    }

    public static AuthorizationDecision deny(String code, String message, String path) {
        return new AuthorizationDecision(false, new Reason(code, message, path));
    }
}
