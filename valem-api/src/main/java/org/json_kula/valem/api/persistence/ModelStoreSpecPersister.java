package org.json_kula.valem.api.persistence;

import org.json_kula.valem.core.model.ModelSpec;
import org.json_kula.valem.core.state.Snapshot;
import org.json_kula.valem.persistence.ModelStore;
import org.json_kula.valem.service.ModelService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * The single place that writes a model's spec (and, on creation, its baseline snapshot) to the
 * {@link ModelStore}. Installed on {@link ModelService#setSpecPersister} so that <em>every</em> creator
 * of a model, the REST controller and a plugin executor calling {@code service.createModel} alike,
 * gets a model that survives a restart. Errors are logged and swallowed: a persistence hiccup must not
 * fail the create/evolve.
 */
public final class ModelStoreSpecPersister implements ModelService.SpecPersister {

    private static final Logger log = LoggerFactory.getLogger(ModelStoreSpecPersister.class);

    private final ModelStore store;

    public ModelStoreSpecPersister(ModelStore store) {
        this.store = store;
    }

    @Override
    public void persist(String modelId, ModelSpec spec, Snapshot baseline) {
        try { store.saveSpec(modelId, spec); }
        catch (IOException e) {
            log.warn("Failed to persist spec for model '{}': {}", modelId, e.getMessage());
        }
        if (baseline != null) {
            try { store.saveSnapshot(modelId, baseline); }
            catch (IOException e) {
                log.warn("Failed to persist baseline snapshot for model '{}': {}", modelId, e.getMessage());
            }
        }
    }

    @Override
    public void delete(String modelId) {
        try { store.delete(modelId); }
        catch (IOException e) {
            // Surfaced, not swallowed: ModelService aborts the delete and keeps the model (SpecPersister#delete).
            throw new java.io.UncheckedIOException("Failed to delete persisted data for model '" + modelId + "'", e);
        }
    }
}
