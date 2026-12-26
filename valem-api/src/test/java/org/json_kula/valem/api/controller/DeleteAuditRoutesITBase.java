package org.json_kula.valem.api.controller;

import org.json_kula.valem.persistence.ModelStore;
import org.json_kula.valem.persistence.audit.AuditStore;
import org.json_kula.valem.service.AuthorizationDecision;
import org.json_kula.valem.service.AuthorizationDeniedException;
import org.json_kula.valem.service.AuthorizationHook;
import org.json_kula.valem.service.DeleteOptions;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Per-route delete behaviour against a REAL audit store: every route removes the model and its persisted spec,
 * but only the REST route (an explicit administrative action) removes the audit trail. The MCP delete and the
 * console delete both call {@code ModelService.deleteModel} without options, so the audit is retained.
 */
abstract class DeleteAuditRoutesITBase {

    @TestConfiguration
    static class PolicyConfig {
        @Bean
        AuthorizationHook deletePolicy() {
            return r -> "delete".equals(r.source()) && "mallory".equals(r.actor())
                    ? AuthorizationDecision.deny("denied-actor", "mallory may not delete")
                    : AuthorizationDecision.allow();
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ModelService service;
    @Autowired ModelStore modelStore;
    @Autowired AuditStore auditStore;

    /** Creates a model and makes one mutation so it has a real audit trail. */
    private void modelWithAudit(String id) throws Exception {
        mvc.perform(post("/models").contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"" + id + "\",\"schema\":{}}")).andExpect(status().isCreated());
        mvc.perform(post("/models/" + id + "/mutations").contentType(MediaType.APPLICATION_JSON)
                .content("{ \"$.x\": 1 }")).andExpect(status().isOk());
        assertThat(auditStore.isEnabled()).isTrue();
        assertThat(auditStore.count(id)).isGreaterThan(0);
        assertThat(modelStore.loadSpec(id)).isPresent();
    }

    @Test
    void rest_delete_removes_the_audit_and_the_spec() throws Exception {
        modelWithAudit("da-rest");
        mvc.perform(delete("/models/da-rest").header("X-Valem-Actor", "admin")).andExpect(status().isNoContent());
        assertThat(auditStore.count("da-rest")).isZero();
        assertThat(modelStore.loadSpec("da-rest")).isEmpty();
    }

    @Test
    void mcp_delete_retains_the_audit_and_removes_the_spec_so_the_model_does_not_resurrect() throws Exception {
        modelWithAudit("da-mcp");
        long before = auditStore.count("da-mcp");
        service.deleteModel("da-mcp", "admin");   // exactly what the MCP delete_model tool calls
        assertThat(auditStore.count("da-mcp")).isEqualTo(before);
        assertThat(modelStore.loadSpec("da-mcp")).isEmpty();
        assertThat(service.listModels()).doesNotContain("da-mcp");
    }

    @Test
    void console_delete_retains_the_audit() throws Exception {
        modelWithAudit("da-console");
        long before = auditStore.count("da-console");
        service.deleteModel("da-console");   // exactly what the console DELETE command calls (no actor)
        assertThat(auditStore.count("da-console")).isEqualTo(before);
        assertThat(modelStore.loadSpec("da-console")).isEmpty();
    }

    @Test
    void an_explicit_delete_audit_option_removes_the_audit_for_any_caller() throws Exception {
        modelWithAudit("da-opt");
        service.deleteModel("da-opt", "admin", DeleteOptions.withAudit());
        assertThat(auditStore.count("da-opt")).isZero();
    }

    @Test
    void a_denied_delete_retains_everything() throws Exception {
        modelWithAudit("da-deny");
        long before = auditStore.count("da-deny");
        mvc.perform(delete("/models/da-deny").header("X-Valem-Actor", "mallory")).andExpect(status().isForbidden());
        assertThatThrownBy(() -> service.deleteModel("da-deny", "mallory", DeleteOptions.withAudit()))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(auditStore.count("da-deny")).isEqualTo(before);
        assertThat(modelStore.loadSpec("da-deny")).isPresent();
        assertThat(service.listModels()).contains("da-deny");
    }
}
