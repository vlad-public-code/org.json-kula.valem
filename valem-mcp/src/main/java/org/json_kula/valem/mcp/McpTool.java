package org.json_kula.valem.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One tool contributed by a {@link McpToolProvider}.
 *
 * @param name         unique tool name ({@code [A-Za-z0-9_.-]}, at most 64 characters)
 * @param title        human title
 * @param description  what the tool does, written for the calling model
 * @param inputSchema  JSON Schema of the arguments (an object schema). An optional string {@code actor} property
 *                     is added when the schema does not declare it.
 * @param outputSchema optional JSON Schema of {@code structuredContent}; null when the result is freeform
 * @param annotations  required safety annotations
 * @param handler      the implementation
 */
public record McpTool(String name, String title, String description, ObjectNode inputSchema,
                      ObjectNode outputSchema, McpToolAnnotations annotations, McpToolHandler handler) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    public McpTool {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid MCP tool name '" + name + "' (use [A-Za-z0-9_.-], max 64)");
        }
        Objects.requireNonNull(title, "title of tool '" + name + "'");
        Objects.requireNonNull(description, "description of tool '" + name + "'");
        Objects.requireNonNull(inputSchema, "inputSchema of tool '" + name + "'");
        Objects.requireNonNull(annotations, "annotations of tool '" + name
                + "' (readOnly/destructive/idempotent are required)");
        Objects.requireNonNull(handler, "handler of tool '" + name + "'");
    }

    /** As the full constructor, with no {@code outputSchema}. */
    public McpTool(String name, String title, String description, ObjectNode inputSchema,
                   McpToolAnnotations annotations, McpToolHandler handler) {
        this(name, title, description, inputSchema, null, annotations, handler);
    }
}
