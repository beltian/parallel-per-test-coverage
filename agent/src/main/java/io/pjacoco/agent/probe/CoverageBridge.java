package io.pjacoco.agent.probe;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.store.TestStore;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The surface instrumented bytecode calls. Signature is fixed by the descriptor the advice emits
 * ({@code (Ljava/lang/Class;JI)V}); do not change it. Validated in {@code spike/}.
 */
public final class CoverageBridge {
    private static final Map<String, Integer> PROBE_COUNTS = new ConcurrentHashMap<String, Integer>();
    private static volatile Metrics metrics;
    private static volatile DropAttributor attributor;
    private CoverageBridge() {}

    public static void bindMetrics(Metrics m) { metrics = m; }
    public static void bindAttributor(DropAttributor a) { attributor = a; }

    /** Instrument time: authoritative probe count per class (VM/slash name).
     *  KNOWN LIMITATION: keyed by name only — when multiple classloaders load different versions
     *  of the same class name (different probe counts), the last instrumented one wins and excess
     *  probes from the other version are dropped by the {@code probeId < p.length} guard in
     *  {@code TestStore.record}. Keying by classId would require widening the reflection surface
     *  into jacoco's ClassInstrumenter internals; per-class exec data itself is already
     *  classId-keyed, so the blast radius is bounded to the probe-count hint. */
    public static void setTotalProbeCount(String className, int count) {
        PROBE_COUNTS.put(className, count);
    }

    /** Probe-array length for {@code vmName} (falls back to {@code probeId + 1} if unknown). */
    static int probeCount(String vmName, int probeId) {
        Integer count = PROBE_COUNTS.get(vmName);
        return count != null ? count.intValue() : probeId + 1;
    }

    /** Hot path (per probe hit). MUST be cheap and MUST NEVER throw into application code. */
    public static void recordCoverage(Class<?> clazz, long classId, int probeId) {
        // HOT-PATH-BEGIN
        try {
            TestStore store = CoverageContext.get();
            if (store == null) {
                Metrics m = metrics;
                if (m != null) m.droppedNoContext.incrementAndGet();
                DropAttributor a = attributor;
                if (a != null) a.attribute(clazz, classId, probeId);
                return;                                  // untagged thread: drop, but now counted + attributed
            }
            String name = clazz.getName().replace('.', '/');
            Integer count = PROBE_COUNTS.get(name);
            store.record(classId, name, probeId, count != null ? count.intValue() : probeId + 1);
        } catch (Throwable t) {
            Metrics m = metrics;
            if (m != null) m.swallowedExceptions.incrementAndGet();
            // swallow: coverage loss is acceptable, an app crash is not
        }
        // HOT-PATH-END
    }

    public static void clear() { CoverageContext.clear(); }
}
