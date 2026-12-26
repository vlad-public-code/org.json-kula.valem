---
title: Add MCP tools (McpToolProvider)
parent: Extending
nav_order: 7
description: "Contribute your own tools to the Valem MCP server with the McpToolProvider SPI: ServiceLoader or Spring bean, name-clash rules, the actor argument, and a minimal example."
---

# Add MCP tools with `McpToolProvider`
{: .no_toc }

A plugin can add tools to the Valem MCP server without forking `ToolRegistry`. The server asks every registered
`McpToolProvider` for its tools when it builds its tool registry and lists them after the built-ins.

## Where the SPI works

Every mode builds its tools through the same registry, so the SPI works in all of them:

| Mode | How a provider is found |
|---|---|
| stdio jar (`valem-mcp`, embedded or `--url` remote) | `ServiceLoader` (`META-INF/services/org.json_kula.valem.mcp.McpToolProvider`) on the classpath |
| In-process `new McpServer(service, mapper)` | `ServiceLoader`; or pass providers explicitly with `new McpServer(service, mapper, providers)` |
| Hosted `/mcp` endpoint (`valem-web`, also the sandbox's `remote_with_browser` pairing) | `ServiceLoader` **and** any `McpToolProvider` Spring bean |

A provider that is both a bean and a service entry is registered once (matched by class, with a WARN).

## The contract

```java
public interface McpToolProvider {
    List<McpTool> tools(McpToolContext ctx);
}

public record McpToolContext(ModelOperations models, ObjectMapper mapper) {
    ModelOperations readOnlyModels();   // the same models, writes always refused
}

public record McpTool(String name, String title, String description, ObjectNode inputSchema,
                      ObjectNode outputSchema /* nullable */, McpToolAnnotations annotations, McpToolHandler handler) {}

public record McpToolAnnotations(boolean readOnly, boolean destructive, boolean idempotent) {}

@FunctionalInterface
public interface McpToolHandler { Object handle(JsonNode args, String actor) throws Exception; }
```

- **Annotations are required.** There is no default: `McpTool` rejects a null `annotations`. Use
  `McpToolAnnotations.reads()`, `.write(idempotent)` or `.destroys()`.
- **Name clashes fail startup.** A tool name equal to a built-in's or to another provider's is an
  `IllegalStateException` naming both sides, thrown when the registry is built (for the hosted endpoint, once at
  application start, not at the first agent connection). Valem never silently shadows a tool. A provider is
  registered all-or-nothing.
- **Models only through `ctx.models()`, a restricted facade.** `ctx.models()` is a `final` forwarding class over the
  `ModelOperations` methods the built-in tools use. It is **not** a `ModelService`: casting it to one throws
  `ClassCastException`, it has no accessor to what it forwards to and cannot be subclassed, so a provider cannot reach
  `setAuthorizationHook`, `completeFoldback`, the source/origin/effectId overload of `mutate`, the delete listeners or a
  persister. Its writes are ordinary client writes, so the [authorization hook]({% link extending/actor-and-authorization.md %}),
  the audit trail and persistence apply exactly as to a built-in tool's. `deleteModel` from a provider cannot ask for the
  audit trail to be deleted.
- **`readOnly` is enforced, not trusted.** While a tool declared `readOnly` runs, every mutating method of the facade
  (`createModel`, `mutate`, `patchMutate`, `restore`, `evolveSpec`, `deleteModel`, `uploadBlob`) throws
  `UnsupportedOperationException`, which the caller sees as a tool error. `ctx.readOnlyModels()` is a view that always
  refuses writes. (The mark is per calling thread: a handler that hands work to a thread of its own escapes it, which
  is why providers are trusted code, below.)
- **`actor`.** The registry adds an optional string `actor` property to the tool's input schema, validates it like the
  built-ins (a non-string is a tool error, blank means none) and hands the result to the handler. Pass it to the
  `ModelOperations` write you make, e.g. `ctx.models().mutate(id, mutations, actor)`. **`actor` is reserved:** a
  provider whose `inputSchema` declares an `actor` property is rejected at registration.
- **Input schema limits.** At most 64 KB serialised, and no `$ref` / `$dynamicRef` (inline the definition). A violation
  fails registration like a name clash.
- **Errors are sanitised.** An exception from a provider handler becomes an `isError` result whose text is a short
  (at most 300 characters) message with no stack trace and no exception class name, in which URLs (including `jdbc:`
  connection strings), `password=`/`token=`/`api key` style pairs, `Bearer` credentials and long token-like strings are
  replaced by `[url]` / `[redacted]`. A message-less failure reads "The tool failed." Valem's own typed failures
  (`AuthorizationDeniedException`, constraint and schema violations) keep their structured form. The built-in tools
  return their own messages unchanged; only provider tools are sanitised, because only their exceptions are
  third-party text.
- **Per-session robustness.** `tools(ctx)` is called when the registry is built: once at application start (strict: a
  throwing or invalid provider fails startup) and again for **every hosted MCP session** (lenient: an exception, an
  invalid or clashing tool makes Valem log a WARN naming the provider class and a sanitised message, skip that provider
  for that session and keep the built-in tools and the other providers working). One intermittently failing provider
  therefore cannot break new `/mcp` sessions.
- **Deadline and executor.** Provider handlers do not run on the request thread (the hosted server may have a single
  carrier thread). They run on a dedicated bounded executor (daemon threads named `valem-mcp-provider-N`, at most
  `-Dvalem.mcp.provider.max-threads`, default 8, plus a 64-deep queue; a full queue answers "busy"). Each call has a
  deadline, `-Dvalem.mcp.provider.timeout-ms`, default 30000: on expiry the call returns a sanitised `isError` and the
  handler thread is interrupted. A handler that ignores interruption keeps its pool thread, which is bounded, but make
  blocking calls interruptible. Thread-locals of the calling request (security or MDC context) are not propagated.
- **Duplicates.** Two instances of the same provider class (for example a bean and a `ServiceLoader` entry, or two
  beans) are collapsed to the first, with a WARN.

## Trust model and what `ctx.models()` is scoped to

A provider is **trusted code running in the server process**. The facade stops accidents (a provider casting to
`ModelService`, a "read-only" tool that writes, a hook swapped by mistake); it does not sandbox a provider that is
actively hostile: it can use reflection, spawn threads or open files. It is also *inside* the
[effectId trust boundary]({% link extending/actor-and-authorization.md %}): it is not given the engine-only write APIs,
but code in the same process could call them. Do not load a provider you would not load as a library.

**Provider objects are singletons shared by all sessions.** The same instance serves every MCP session and every
concurrent call (handlers run on a pool), so it must be thread-safe and must not keep per-session state in fields.
`tools(ctx)` is called per session but the objects it returns should be stateless.

**Scope of `ctx.models()`.** It is whatever `ModelOperations` the hosting MCP server was given:

- stdio jar, embedded: the process's own `ModelService` (that session's models).
- stdio jar `--url` remote: a client of that remote server.
- Hosted `/mcp` in `valem-web`: the **process-wide** `ModelService` - every session, every provider and the REST API
  see the same models. A provider tool can read and (subject to the hook and the `actor` it passes) write any of them.
- `remote_with_browser` pairing (`McpServer.remoteWithBrowserOperations`): the per-session paired-browser facade, so a
  provider sees only that session's models, and every call fails until pairing completes. A host that embeds the hosted
  `/mcp` endpoint with its own session-scoped `ModelOperations` gets the same scoping; Valem itself does not add any.

- `tools(ctx)` runs once per registry (the hosted endpoint builds one per MCP session, plus a startup check), so keep
  it cheap.

## Minimal example

```java
package com.example;

public final class CountProvider implements McpToolProvider {
    private static final ObjectMapper M = new ObjectMapper();

    @Override
    public List<McpTool> tools(McpToolContext ctx) {
        ObjectNode input = M.createObjectNode();
        input.put("type", "object");
        input.putObject("properties");
        return List.of(new McpTool(
                "count_models", "Count models", "How many models are registered.", input,
                McpToolAnnotations.reads(),
                (args, actor) -> M.createObjectNode().put("count", ctx.models().listModels().size())));
    }
}
```

Register it by listing the class in `META-INF/services/org.json_kula.valem.mcp.McpToolProvider`:

```
com.example.CountProvider
```

or, on the hosted endpoint, expose it as a bean:

```java
@Bean McpToolProvider countProvider() { return new CountProvider(); }
```
