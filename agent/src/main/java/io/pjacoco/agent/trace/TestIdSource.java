package io.pjacoco.agent.trace;

public interface TestIdSource {
    /** @return current coverage key, or null if this source cannot resolve one (fall through). */
    String currentKey();

    /** Short label recorded in the sidecar's {@code keySource} when this source supplied the key. */
    default String sourceName() { return null; }
}
