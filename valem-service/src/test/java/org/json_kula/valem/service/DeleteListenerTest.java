package org.json_kula.valem.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.core.model.ModelSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A delete listener fires once after a successful delete, never for a denied or failed one. */
class DeleteListenerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ModelService service;
    private final List<String> fired = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        service = new ModelService(new ModelRegistry(), new InMemoryBlobStore());
        service.createModel(MAPPER.readValue("{\"id\":\"m1\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
        service.addDeleteListener(fired::add);
    }

    @Test
    void fires_once_with_the_model_id_after_a_delete_without_and_with_actor() throws Exception {
        service.deleteModel("m1");
        assertThat(fired).containsExactly("m1");
        service.createModel(MAPPER.readValue("{\"id\":\"m2\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
        service.deleteModel("m2", "alice");
        assertThat(fired).containsExactly("m1", "m2");
    }

    @Test
    void the_model_is_already_gone_when_the_listener_runs() {
        List<Boolean> gone = new ArrayList<>();
        service.addDeleteListener(id -> gone.add(!service.listModels().contains(id)));
        service.deleteModel("m1");
        assertThat(gone).containsExactly(true);
    }

    @Test
    void a_denied_delete_fires_nothing_and_keeps_the_model() {
        service.setAuthorizationHook(r -> AuthorizationDecision.deny("no", "no"));
        assertThatThrownBy(() -> service.deleteModel("m1", "mallory")).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(fired).isEmpty();
        assertThat(service.listModels()).contains("m1");
    }

    @Test
    void deleting_an_unknown_model_fires_nothing() {
        assertThatThrownBy(() -> service.deleteModel("nope")).isInstanceOf(ModelNotFoundException.class);
        assertThat(fired).isEmpty();
    }

    @Test
    void a_throwing_listener_is_logged_not_propagated_and_does_not_stop_the_others() {
        List<String> second = new ArrayList<>();
        service.addDeleteListener(id -> { throw new IllegalStateException("boom"); });
        service.addDeleteListener(second::add);
        service.deleteModel("m1");   // does not throw
        assertThat(fired).containsExactly("m1");
        assertThat(second).containsExactly("m1");
        assertThat(service.listModels()).doesNotContain("m1");
    }

    @Test
    void a_removed_listener_is_not_called() {
        List<String> extra = new ArrayList<>();
        ModelService.DeleteListener l = extra::add;
        service.addDeleteListener(l);
        service.removeDeleteListener(l);
        service.deleteModel("m1");
        assertThat(extra).isEmpty();
        assertThat(fired).containsExactly("m1");
    }

    @Test
    void the_spec_persister_is_told_before_listeners_and_its_failure_aborts_the_delete() {
        List<String> order = new ArrayList<>();
        service.setSpecPersister(new ModelService.SpecPersister() {
            @Override public void persist(String id, ModelSpec spec, org.json_kula.valem.core.state.Snapshot b) {}
            @Override public void delete(String id) { order.add("persister"); throw new RuntimeException("disk"); }
        });
        service.addDeleteListener(id -> order.add("listener"));
        assertThatThrownBy(() -> service.deleteModel("m1")).isInstanceOf(ModelDeleteFailedException.class);
        assertThat(order).containsExactly("persister");          // no listener for an aborted delete
        assertThat(service.listModels()).contains("m1");          // model kept, not half-deleted
    }

    @Test
    void the_spec_persister_is_told_before_listeners() {
        List<String> order = new ArrayList<>();
        service.setSpecPersister(new ModelService.SpecPersister() {
            @Override public void persist(String id, ModelSpec spec, org.json_kula.valem.core.state.Snapshot b) {}
            @Override public void delete(String id) { order.add("persister"); }
        });
        service.addDeleteListener(id -> order.add("listener"));
        service.deleteModel("m1");
        assertThat(order).containsExactly("persister", "listener");
    }

    @Test
    void listeners_receive_the_options_and_the_default_keeps_the_audit() throws Exception {
        List<Boolean> audit = new ArrayList<>();
        service.addDeleteListener(new ModelService.DeleteListener() {
            @Override public void onDeleted(String id) { audit.add(null); }
            @Override public void onDeleted(String id, DeleteOptions o) { audit.add(o.deleteAudit()); }
        });
        service.deleteModel("m1");
        service.createModel(MAPPER.readValue("{\"id\":\"m2\",\"version\":\"1.0.0\",\"schema\":{}}", ModelSpec.class));
        service.deleteModel("m2", null, DeleteOptions.withAudit());
        assertThat(audit).containsExactly(false, true);
        assertThat(DeleteOptions.DEFAULT.deleteAudit()).isFalse();
    }
}
