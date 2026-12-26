package org.json_kula.valem.mcp;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Limits and plumbing for tools contributed by a {@link McpToolProvider}: error sanitising, the dedicated bounded
 * executor provider handlers run on, and the schema limits.
 *
 * <p>The built-in tools return an exception's message as is (their messages are Valem's own). A provider's
 * exception can carry anything - a connection string, a credential, a stack trace - and goes to the calling
 * model, so provider failures pass through {@link #sanitize} first.
 */
final class ProviderSupport {

    private ProviderSupport() {}

    /** Largest accepted provider {@code inputSchema} (serialised JSON). */
    static final int MAX_INPUT_SCHEMA_BYTES = 64 * 1024;
    /** Longest error message returned to the caller for a failed provider tool. */
    static final int MAX_ERROR_CHARS = 300;
    /** Default per-call deadline of a provider tool, overridable with {@code -Dvalem.mcp.provider.timeout-ms}. */
    static final long DEFAULT_TIMEOUT_MS = 30_000;

    static long configuredTimeoutMs() {
        String v = System.getProperty("valem.mcp.provider.timeout-ms");
        if (v != null) {
            try {
                long ms = Long.parseLong(v.trim());
                if (ms > 0) return ms;
            } catch (NumberFormatException ignored) { /* fall through to the default */ }
        }
        return DEFAULT_TIMEOUT_MS;
    }

    // ── executor ────────────────────────────────────────────────────────────────

    private static final class Holder {
        static final ThreadPoolExecutor EXECUTOR = create();
    }

    /**
     * The process-wide executor provider handlers run on: platform daemon threads, bounded in both threads
     * ({@code -Dvalem.mcp.provider.max-threads}, default 8) and queue (64), so a provider that blocks can never
     * pin the single carrier thread the hosted server runs requests on, and a flood cannot exhaust memory. A full
     * queue rejects the call (reported as a sanitised error).
     */
    static ThreadPoolExecutor executor() {
        return Holder.EXECUTOR;
    }

    private static ThreadPoolExecutor create() {
        int threads = 8;
        String v = System.getProperty("valem.mcp.provider.max-threads");
        if (v != null) {
            try { threads = Math.max(1, Integer.parseInt(v.trim())); } catch (NumberFormatException ignored) { /* default */ }
        }
        AtomicInteger n = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "valem-mcp-provider-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor ex = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64), factory, new ThreadPoolExecutor.AbortPolicy());
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    // ── error sanitising ────────────────────────────────────────────────────────

    private static final Pattern URL_LIKE = Pattern.compile("(?i)\\b[a-z][a-z0-9+.\\-]*://\\S+|\\bjdbc:\\S+");
    private static final Pattern CREDENTIAL_PAIR = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|token|api[_-]?key|authorization|credentials?|access[_-]?key|private[_-]?key)"
                    + "\\b\\s*[=:]\\s*\\S+");
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(bearer|basic)\\s+\\S+");
    private static final Pattern KEY_PREFIX = Pattern.compile("\\b(?:sk|pk|rk|ghp|gho|ghs|glpat|xox[a-z])[-_][A-Za-z0-9_\\-]{8,}");
    private static final Pattern LONG_TOKEN = Pattern.compile("\\b[A-Za-z0-9_\\-+/=]{32,}\\b");
    private static final Pattern STACK_FRAME = Pattern.compile("(?m)^\\s*(at\\s+\\S+.*|\\.\\.\\. \\d+ more|Caused by:.*)$");

    /**
     * A safe, short description of a provider failure: no stack trace, no exception class name, URLs (including
     * {@code jdbc:} strings) and credential-looking values removed, at most {@value #MAX_ERROR_CHARS} characters.
     */
    static String sanitize(Throwable t) {
        String m = t == null ? null : t.getMessage();
        if (m == null || m.isBlank()) return "The tool failed.";
        m = STACK_FRAME.matcher(m).replaceAll("");
        m = URL_LIKE.matcher(m).replaceAll("[url]");
        m = CREDENTIAL_PAIR.matcher(m).replaceAll("$1=[redacted]");
        m = BEARER.matcher(m).replaceAll("$1 [redacted]");
        m = KEY_PREFIX.matcher(m).replaceAll("[redacted]");
        m = LONG_TOKEN.matcher(m).replaceAll("[redacted]");
        m = m.replaceAll("\\s+", " ").trim();
        if (m.isEmpty()) return "The tool failed.";
        return m.length() <= MAX_ERROR_CHARS ? m : m.substring(0, MAX_ERROR_CHARS - 1) + "…";
    }
}
