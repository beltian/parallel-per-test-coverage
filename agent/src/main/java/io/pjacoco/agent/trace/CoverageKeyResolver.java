package io.pjacoco.agent.trace;

import java.util.List;

/**
 * Resolves a coverage key from an ordered list of {@link TestIdSource}s.
 * Returns the first non-null key; sources that throw are skipped (best-effort, REQ-003).
 */
public final class CoverageKeyResolver {
    private final List<TestIdSource> sources;

    public CoverageKeyResolver(List<TestIdSource> sources) {
        this.sources = sources;
    }

    /**
     * Iterates sources in order and returns the first non-null key.
     *
     * @return the first non-null key, or {@code null} if all sources returned null or threw.
     */
    public String resolve() {
        String[] r = resolveWithSource();
        return r == null ? null : r[0];
    }

    /**
     * As {@link #resolve()}, also naming the source that supplied the key.
     *
     * @return {@code {key, sourceName}} (sourceName may be null), or {@code null} if no source resolved a key.
     */
    public String[] resolveWithSource() {
        for (TestIdSource source : sources) {
            try {
                String key = source.currentKey();
                if (key != null) return new String[] {key, source.sourceName()};
            } catch (Throwable ignored) {
                // best-effort: a throwing source is skipped, not fatal (REQ-003)
            }
        }
        return null;
    }
}
