package org.json_kula.valem.api.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.json_kula.valem.api.registry.ModelLoader;
import org.json_kula.valem.core.blob.InMemoryBlobStore;
import org.json_kula.valem.persistence.ModelStore;
import org.json_kula.valem.service.ModelRegistry;
import org.json_kula.valem.service.ModelService;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What a client wrote is what a restart brings back: every kind of write goes through the real endpoint into the
 * filesystem store, and a second service loaded from that store must hold the same document as the live one.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PersistedMutationsMatchLiveStateTest {

    @TempDir static Path dir;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("valem.persistence-dir", () -> dir.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ModelStore store;
    @Autowired ModelService live;

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"$.items[1].qty\": 7}",                       // a field of an array element
            "{\"$.tags[0]\": \"z\"}",                        // an element itself: replaced, not inserted
            "{\"$.items[2].qty\": 9}",                       // an element that does not exist yet
            "{\"$.matrix[1][0]\": 5}",                       // nested arrays
            "{\"$.tags[0]\": null}",                         // null stays in place, later elements do not move
            "{\"$.items[0].qty\": null}",
            "{\"$.name\": null}",
            "{\"$.name\": \"n2\", \"$.items[0].qty\": 3}",   // mixed with an ordinary write
            "{\"items.0.qty\": 4}",                          // the older dot-index form
            "{\"$.map.a/b~c\": 1}"                           // characters a JSON Pointer escapes
    })
    void aRestartBringsBackWhatWasWritten(String mutations) throws Exception {
        String id = "m-" + UUID.randomUUID();
        mvc.perform(post("/models").contentType(MediaType.APPLICATION_JSON).content("""
                {"id": "%s", "version": "1.0.0", "schema": {"type": "object", "properties": {
                   "items": {"type": "array", "items": {"type": "object"}}}},
                 "derivations": [{"path": "$.greeting", "expr": "'hi ' & name"}]}""".formatted(id)))
                .andExpect(status().isCreated());
        mutate(id, "{\"$.name\": \"n\", \"$.items\": [{\"qty\": 1}, {\"qty\": 2}], \"$.tags\": [\"a\", \"b\", \"c\"], "
                + "\"$.matrix\": [[1, 2], [3, 4]], \"$.map\": {}}");
        mutate(id, mutations);

        ModelService restarted = new ModelService(new ModelRegistry(), new InMemoryBlobStore(), 10, 1000);
        new ModelLoader(store, restarted).run(null);

        JsonNode expected = live.getState(id, null);
        assertThat(restarted.getState(id, null)).isEqualTo(expected);
    }

    private void mutate(String id, String body) throws Exception {
        mvc.perform(post("/models/" + id + "/mutations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }
}
