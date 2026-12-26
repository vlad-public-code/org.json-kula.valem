package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.json_kula.valem.service.ModelOperations;

/**
 * What a {@link McpToolProvider} gets: the model operations the built-in tools use (same hook, audit and
 * persistence path) and the server's {@link ObjectMapper}.
 *
 * <p>{@link #models()} is a restricted facade, never the underlying {@code ModelService}: it cannot be cast to
 * it, forwards only the {@link ModelOperations} methods, and refuses writes from a tool declared
 * {@code readOnly}. See the provider documentation for what it is scoped to in each hosting mode (in short: it
 * is whatever model set the hosting MCP server was given - process-wide for the hosted {@code /mcp} endpoint,
 * the paired session's models for {@code remote_with_browser}).
 */
public record McpToolContext(ModelOperations models, ObjectMapper mapper) {

    /**
     * The same models through a facade whose mutating methods always throw - hand this to code that must only
     * read. (A tool declared {@code readOnly} is held to this even when it uses {@link #models()}.)
     */
    public ModelOperations readOnlyModels() {
        return models instanceof ProviderModelOperations p ? p.readOnlyView()
                : new ProviderModelOperations(models).readOnlyView();
    }
}
