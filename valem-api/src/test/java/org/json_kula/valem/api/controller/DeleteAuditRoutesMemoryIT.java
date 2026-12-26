package org.json_kula.valem.api.controller;

import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** {@link DeleteAuditRoutesITBase} against the in-memory audit store. */
@SpringBootTest(properties = {"valem.storage.type=filesystem", "valem.storage.audit-type=memory"})
@AutoConfigureMockMvc
@Import(DeleteAuditRoutesITBase.PolicyConfig.class)
class DeleteAuditRoutesMemoryIT extends DeleteAuditRoutesITBase {

    @org.springframework.test.context.DynamicPropertySource
    static void persistenceDir(org.springframework.test.context.DynamicPropertyRegistry registry) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("valem-delete-audit-mem");
        registry.add("valem.persistence-dir", dir::toString);
    }
}
