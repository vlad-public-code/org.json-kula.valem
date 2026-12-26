package org.json_kula.valem.api.controller;

import org.json_kula.valem.persistence.ModelStore;
import org.json_kula.valem.service.AuthorizationDecision;
import org.json_kula.valem.service.AuthorizationHook;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The delete listener fires once per delete whether the delete came through REST or straight through the
 * service (which is the path MCP and the console take), never for a denied delete, and every route removes the
 * persisted entry.
 */
@SpringBootTest(properties = {"valem.storage.type=filesystem", "valem.storage.audit-type=memory"})
@AutoConfigureMockMvc
@Import(DeleteListenerIT.PolicyConfig.class)
class DeleteListenerIT {

    @TestConfiguration
    static class PolicyConfig {
        @Bean
        AuthorizationHook deletePolicy() {
            return r -> "delete".equals(r.source()) && !"admin".equals(r.actor())
                    ? AuthorizationDecision.deny("not-admin", "only admins may delete")
                    : AuthorizationDecision.allow();
        }
    }

    @org.springframework.test.context.DynamicPropertySource
    static void persistenceDir(org.springframework.test.context.DynamicPropertyRegistry registry) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("valem-delete-listener-it");
        registry.add("valem.persistence-dir", dir::toString);
    }

    @Autowired MockMvc mvc;
    @Autowired ModelService service;
    @Autowired ModelStore modelStore;

    private final List<String> fired = new CopyOnWriteArrayList<>();

    @BeforeEach
    void listen() {
        service.addDeleteListener(fired::add);
    }

    private void create(String id) throws Exception {
        mvc.perform(post("/models").contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"" + id + "\",\"schema\":{}}")).andExpect(status().isCreated());
    }

    @Test
    void rest_delete_fires_the_listener_once_and_removes_the_persisted_spec() throws Exception {
        create("dl-rest");
        assertThat(modelStore.loadSpec("dl-rest")).isPresent();

        mvc.perform(delete("/models/dl-rest").header("X-Valem-Actor", "admin")).andExpect(status().isNoContent());

        assertThat(fired.stream().filter("dl-rest"::equals).count()).isEqualTo(1);
        assertThat(modelStore.loadSpec("dl-rest")).isEmpty();
        mvc.perform(get("/models/dl-rest/state")).andExpect(status().isNotFound());
    }

    @Test
    void a_service_level_delete_the_mcp_and_console_path_fires_once_and_also_removes_the_persisted_spec()
            throws Exception {
        create("dl-svc");
        assertThat(modelStore.loadSpec("dl-svc")).isPresent();

        service.deleteModel("dl-svc", "admin");

        assertThat(fired.stream().filter("dl-svc"::equals).count()).isEqualTo(1);
        assertThat(modelStore.loadSpec("dl-svc")).isEmpty();
    }

    @Test
    void a_denied_delete_fires_nothing_and_removes_nothing() throws Exception {
        create("dl-deny");

        mvc.perform(delete("/models/dl-deny").header("X-Valem-Actor", "mallory")).andExpect(status().isForbidden());
        try {
            service.deleteModel("dl-deny", "mallory");
        } catch (org.json_kula.valem.service.AuthorizationDeniedException expected) {
            // denied, as intended
        }

        assertThat(fired).doesNotContain("dl-deny");
        assertThat(modelStore.loadSpec("dl-deny")).isPresent();
        mvc.perform(get("/models/dl-deny/state")).andExpect(status().isOk());
    }
}
