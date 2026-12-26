package org.json_kula.valem.api.controller;

import org.json_kula.valem.service.AuthorizationDecision;
import org.json_kula.valem.service.AuthorizationHook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code X-Valem-Actor} reaches the audit trail and the authorization hook; a refusal is a 403 carrying
 * the structured reason and leaves the model untouched. The hook bean is picked up by the auto-configuration.
 */
@SpringBootTest(properties = "valem.storage.audit-type=memory")
@AutoConfigureMockMvc
@Import(ActorHeaderAuthorizationIT.PolicyConfig.class)
class ActorHeaderAuthorizationIT {

    @TestConfiguration
    static class PolicyConfig {
        /** Only "approver" may write $.approval; everything else is allowed. */
        @Bean
        AuthorizationHook testPolicy() {
            return r -> {
                if ("delete".equals(r.source()) && !"admin".equals(r.actor())) {
                    return AuthorizationDecision.deny("not-admin", "only admins may delete");
                }
                return r.paths().stream().anyMatch("$.approval"::equals) && !"approver".equals(r.actor())
                        ? AuthorizationDecision.deny("not-approver", "only approvers may decide", "$.approval")
                        : AuthorizationDecision.allow();
            };
        }
    }

    @Autowired MockMvc mvc;

    private void create(String id) throws Exception {
        mvc.perform(post("/models").contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"" + id + "\",\"schema\":{}}")).andExpect(status().isCreated());
    }

    @Test
    void header_is_recorded_in_the_audit_and_absent_header_means_no_actor() throws Exception {
        create("actor-audit");
        mvc.perform(post("/models/actor-audit/mutations").header("X-Valem-Actor", "alice")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}")).andExpect(status().isOk());
        mvc.perform(post("/models/actor-audit/mutations")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 2}")).andExpect(status().isOk());

        mvc.perform(get("/models/actor-audit/audit")).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].actor").doesNotExist())        // newest first
                .andExpect(jsonPath("$[1].actor", is("alice")));
        mvc.perform(get("/models/actor-audit/audit/verify")).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid", is(true)));
    }

    @Test
    void a_refused_write_is_403_with_the_structured_reason_and_changes_nothing() throws Exception {
        create("actor-deny");
        mvc.perform(post("/models/actor-deny/mutations").header("X-Valem-Actor", "mallory")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.approval\": \"yes\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error", is("Forbidden")))
                .andExpect(jsonPath("$.reason.code", is("not-approver")))
                .andExpect(jsonPath("$.reason.message", is("only approvers may decide")))
                .andExpect(jsonPath("$.reason.path", is("$.approval")));
        // No actor at all is refused too.
        mvc.perform(post("/models/actor-deny/mutations")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.approval\": \"yes\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(get("/models/actor-deny/state")).andExpect(status().isOk())
                .andExpect(jsonPath("$.approval").doesNotExist());
        mvc.perform(get("/models/actor-deny/audit")).andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void a_denied_delete_is_403_and_removes_nothing_and_an_allowed_delete_removes_it() throws Exception {
        create("actor-del");
        mvc.perform(post("/models/actor-del/mutations").header("X-Valem-Actor", "approver")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}")).andExpect(status().isOk());

        mvc.perform(delete("/models/actor-del").header("X-Valem-Actor", "mallory"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason.code", is("not-admin")));
        mvc.perform(delete("/models/actor-del")).andExpect(status().isForbidden());   // no actor either

        // Model, state and audit trail are all still there.
        mvc.perform(get("/models/actor-del/state")).andExpect(status().isOk()).andExpect(jsonPath("$.n", is(1)));
        mvc.perform(get("/models/actor-del/audit")).andExpect(jsonPath("$", hasSize(1)));

        mvc.perform(delete("/models/actor-del").header("X-Valem-Actor", "admin"))
                .andExpect(status().isNoContent());
        mvc.perform(get("/models/actor-del/state")).andExpect(status().isNotFound());
    }

    @Test
    void a_malformed_actor_header_is_a_400_and_writes_nothing() throws Exception {
        create("actor-bad");
        String tooLong = "a".repeat(257);
        for (String bad : new String[]{tooLong, "alice\u0001", "alice\nbob", "al\u007fice", "alice​"}) {
            mvc.perform(post("/models/actor-bad/mutations").header("X-Valem-Actor", bad)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}"))
                    .andExpect(status().isBadRequest());
        }
        // Two headers (or one comma-joined value) are not a single identity.
        mvc.perform(post("/models/actor-bad/mutations")
                .header("X-Valem-Actor", "alice", "bob")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/models/actor-bad/mutations").header("X-Valem-Actor", "alice,bob")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/models/actor-bad/audit")).andExpect(jsonPath("$", hasSize(0)));

        // The boundary value is fine.
        mvc.perform(post("/models/actor-bad/mutations").header("X-Valem-Actor", "a".repeat(256))
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}")).andExpect(status().isOk());
    }

    @Test
    void an_actor_full_of_quotes_backslashes_and_json_fragments_round_trips_and_the_chain_still_verifies()
            throws Exception {
        create("actor-json");
        String nasty = "o\"brien\\x\", \"hash\":\"00\"} {\"actor\":\"";
        mvc.perform(post("/models/actor-json/mutations").header("X-Valem-Actor", nasty.replace(",", ";"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.n\": 1}")).andExpect(status().isOk());
        mvc.perform(get("/models/actor-json/audit")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].actor", is(nasty.replace(",", ";").strip())));
        mvc.perform(get("/models/actor-json/audit/verify")).andExpect(jsonPath("$.valid", is(true)));
    }

    @Test
    void the_authorized_actor_can_write_and_a_patch_carries_the_header_too() throws Exception {
        create("actor-ok");
        mvc.perform(post("/models/actor-ok/mutations").header("X-Valem-Actor", "approver")
                .contentType(MediaType.APPLICATION_JSON).content("{\"$.approval\": \"yes\"}"))
                .andExpect(status().isOk());

        mvc.perform(post("/models/actor-ok/mutations/patch").header("X-Valem-Actor", "mallory")
                .contentType("application/json-patch+json")
                .content("[{\"op\":\"add\",\"path\":\"/approval\",\"value\":\"no\"}]"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason.code", is("not-approver")));
        mvc.perform(post("/models/actor-ok/mutations/patch").header("X-Valem-Actor", "carol")
                .contentType("application/json-patch+json")
                .content("[{\"op\":\"add\",\"path\":\"/note\",\"value\":\"hi\"}]"))
                .andExpect(status().isOk());

        mvc.perform(get("/models/actor-ok/audit")).andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].source", is("patch")))
                .andExpect(jsonPath("$[0].actor", is("carol")))
                .andExpect(jsonPath("$[1].actor", is("approver")));
    }
}
