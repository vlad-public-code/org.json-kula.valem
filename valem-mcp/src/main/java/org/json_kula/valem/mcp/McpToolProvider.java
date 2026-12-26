package org.json_kula.valem.mcp;

import java.util.List;

/**
 * Service-provider interface: contributes extra MCP tools to the Valem MCP server without forking the built-in
 * registry.
 *
 * <p>Discovery:
 * <ul>
 *   <li>{@link java.util.ServiceLoader} - list the implementation in
 *       {@code META-INF/services/org.json_kula.valem.mcp.McpToolProvider}. Works in every mode that builds a tool
 *       registry (stdio jar, the in-process {@code McpServer}, and the hosted {@code /mcp} endpoint).</li>
 *   <li>Spring beans - an {@code McpToolProvider} bean is picked up by the hosted {@code /mcp} endpoint
 *       ({@code valem-web}). A provider that is both a bean and a service entry is registered once.</li>
 * </ul>
 *
 * <p>Rules (enforced at registry construction, so a violation fails startup, never at call time):
 * <ul>
 *   <li>Provider tools are registered after the built-ins. A tool name equal to a built-in's or to another
 *       provider's tool name is an {@link IllegalStateException}; nothing is silently shadowed.</li>
 *   <li>Every tool must declare {@link McpToolAnnotations} (read-only / destructive / idempotent).</li>
 *   <li>A provider reaches models only through {@link McpToolContext#models()}, the same
 *       {@link org.json_kula.valem.service.ModelOperations} the built-in tools use, so the authorization hook,
 *       audit and persistence all apply to a provider's writes exactly as to a built-in tool's.</li>
 * </ul>
 *
 * <p>{@link #tools} is called once per tool registry (a hosted server builds one per MCP session), so it must be
 * cheap and must not keep per-call state in the returned handlers beyond what the context gives it.
 */
public interface McpToolProvider {

    /** The tools this provider adds. May be empty, never null. */
    List<McpTool> tools(McpToolContext ctx);
}
