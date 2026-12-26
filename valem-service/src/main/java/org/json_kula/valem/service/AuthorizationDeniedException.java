package org.json_kula.valem.service;

/** Thrown when an {@link AuthorizationHook} refuses a write. Nothing was changed or audited. */
public class AuthorizationDeniedException extends RuntimeException {

    private final transient AuthorizationDecision.Reason reason;
    private final String modelId;
    private final String source;

    public AuthorizationDeniedException(String modelId, String source, AuthorizationDecision.Reason reason) {
        super("Write refused [" + reason.code() + "]" + (reason.message().isEmpty() ? "" : ": " + reason.message()));
        this.modelId = modelId;
        this.source  = source;
        this.reason  = reason;
    }

    public AuthorizationDecision.Reason reason() { return reason; }
    public String modelId() { return modelId; }
    public String source()  { return source; }
}
