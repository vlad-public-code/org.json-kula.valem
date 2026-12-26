package org.json_kula.valem.service;

public class ModelNotFoundException extends RuntimeException {
    public ModelNotFoundException(String id) {
        super("Model not found: " + id);
    }

    /** As above with a reason, e.g. the model was deleted while the caller was waiting for its lock. */
    public ModelNotFoundException(String id, String detail) {
        super("Model not found: " + id + " (" + detail + ")");
    }
}
