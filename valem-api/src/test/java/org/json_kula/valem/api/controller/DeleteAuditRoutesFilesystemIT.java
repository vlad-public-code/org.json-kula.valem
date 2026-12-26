package org.json_kula.valem.api.controller;

import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** {@link DeleteAuditRoutesITBase} against the filesystem audit store (a real on-disk hash chain). */
@SpringBootTest(properties = {"valem.storage.type=filesystem", "valem.storage.audit-type=filesystem"})
@AutoConfigureMockMvc
@Import(DeleteAuditRoutesITBase.PolicyConfig.class)
class DeleteAuditRoutesFilesystemIT extends DeleteAuditRoutesITBase {

    @org.springframework.test.context.DynamicPropertySource
    static void persistenceDir(org.springframework.test.context.DynamicPropertyRegistry registry) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("valem-delete-audit-fs");
        registry.add("valem.persistence-dir", dir::toString);
    }
}
