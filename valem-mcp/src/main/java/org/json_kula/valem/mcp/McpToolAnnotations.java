package org.json_kula.valem.mcp;

/**
 * The MCP tool annotations a provider tool must declare. There is no default: a provider has to say whether its
 * tool only reads, whether it can destroy data and whether repeating it is harmless.
 */
public record McpToolAnnotations(boolean readOnly, boolean destructive, boolean idempotent) {

    /** A tool that changes nothing. */
    public static McpToolAnnotations reads() {
        return new McpToolAnnotations(true, false, true);
    }

    /** A tool that writes but destroys nothing. */
    public static McpToolAnnotations write(boolean idempotent) {
        return new McpToolAnnotations(false, false, idempotent);
    }

    /** A tool that can destroy data. */
    public static McpToolAnnotations destroys() {
        return new McpToolAnnotations(false, true, false);
    }

    public McpToolAnnotations {
        if (readOnly && destructive) {
            throw new IllegalArgumentException("a tool cannot be both readOnly and destructive");
        }
    }
}
