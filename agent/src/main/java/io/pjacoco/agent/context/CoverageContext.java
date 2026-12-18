package io.pjacoco.agent.context;

import io.pjacoco.agent.store.TestStore;

/**
 * The active {@link TestStore} for the current thread, resolved once per request by the inbound
 * activator. The hot path ({@code CoverageBridge.recordCoverage}) only reads this — no registry
 * lookup per probe.
 *
 * <p>A context set from an explicit test key ({@code testKeyHeader}, issue #5) is <em>pinned</em>: a
 * tracer scope entered later on the same thread ({@code TraceScopeBridge}) does not replace it, so an
 * explicit test key wins over the trace id. The pin lives in a second thread-local that only the
 * (per-request) activation paths read; the per-probe hot path never touches it.
 */
public final class CoverageContext {
    private static final ThreadLocal<TestStore> ACTIVE = new ThreadLocal<TestStore>();
    private static final ThreadLocal<Boolean> PINNED = new ThreadLocal<Boolean>();
    private CoverageContext() {}

    /** Set the active store; keeps the current pin flag (restore paths use {@link #restore}). */
    public static void set(TestStore store) { ACTIVE.set(store); }
    public static TestStore get() { return ACTIVE.get(); }
    public static void clear() { ACTIVE.remove(); PINNED.remove(); }

    /** Set {@code store} as active and pin it against tracer-scope overrides on this thread. */
    public static void setPinned(TestStore store) {
        ACTIVE.set(store);
        PINNED.set(Boolean.TRUE);
    }

    /** True if the current context came from an explicit test key and must not be replaced by a tracer scope. */
    public static boolean isPinned() { return PINNED.get() != null; }

    /** Restore a previously captured state (store + pin), e.g. on exit of a nested activation. */
    public static void restore(TestStore store, boolean pinned) {
        if (store == null) {
            clear();
            return;
        }
        ACTIVE.set(store);
        if (pinned) PINNED.set(Boolean.TRUE); else PINNED.remove();
    }
}
