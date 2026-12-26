package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.JsonNode;

/** Executes one provider tool. May throw: the failure becomes an {@code isError} tool result. */
@FunctionalInterface
public interface McpToolHandler {

    /**
     * @param args  the call arguments (never null)
     * @param actor the validated optional {@code actor} argument (null when absent or blank); a non-string
     *              {@code actor} never reaches the handler, the call fails like a built-in's. Pass it on to
     *              {@code ModelOperations} writes so the authorization hook and audit see it.
     */
    Object handle(JsonNode args, String actor) throws Exception;
}
