package org.json_kula.valem.service;

/**
 * What a delete removes beyond the model itself. Every delete removes the live model and its persisted spec and
 * state (a model that is deleted must not come back at the next restart); the audit trail is a separate,
 * deliberate choice because it is the append-only record of what happened to the model.
 *
 * @param deleteAudit also delete the model's audit trail. Default {@code false}: only the REST
 *                    {@code DELETE /models/{id}} route (an explicit administrative action) asks for it; an MCP or
 *                    console delete keeps the audit.
 */
public record DeleteOptions(boolean deleteAudit) {

    /** Remove the model and its persisted spec/state; keep the audit trail. */
    public static final DeleteOptions DEFAULT = new DeleteOptions(false);

    /** As {@link #DEFAULT} and also delete the audit trail. */
    public static DeleteOptions withAudit() {
        return new DeleteOptions(true);
    }
}
