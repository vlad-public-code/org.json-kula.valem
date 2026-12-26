package org.json_kula.valem.service;

/**
 * The persisted spec/state of a model could not be removed, so the delete was aborted and the model is still
 * registered (and still persisted): a delete never leaves a model that silently resurrects at restart.
 * The delete is idempotent; retry it.
 */
public class ModelDeleteFailedException extends RuntimeException {
    public ModelDeleteFailedException(String id, Throwable cause) {
        super("Could not delete the persisted data of model '" + id + "'; the model was kept. Retry the delete.", cause);
    }
}
