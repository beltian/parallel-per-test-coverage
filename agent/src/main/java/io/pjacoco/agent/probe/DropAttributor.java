package io.pjacoco.agent.probe;

import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.nio.file.Path;
import java.util.Collection;

/**
 * Attributes a no-context probe drop to the currently-active in-process test store(s).
 * <ul>
 *   <li>exactly 1 active -> exact attribution (that store's droppedProbes++);</li>
 *   <li>≥2 active -> <b>ambiguous</b>: counted globally ({@code Metrics.ambiguousDrops}) only, NOT
 *       per-test — a context-less drop cannot be blamed on one of several concurrently-running tests
 *       without trace context, and doing so over-flagged every parallel test (CLS-REQ-005, revised P2-4);</li>
 *   <li>0 active -> unattributed (global {@code Metrics.unattributedDrops}).</li>
 * </ul>
 * Invoked only on the already-broken {@code store==null} path, so its cost is never paid by a correct
 * collection. To attribute background-thread coverage to its test, give the SUT trace context
 * (OTel/Brave + {@code traceKeyAutoCreate=true}) or scope {@code includes} to your production packages.
 *
 * <p><b>Diagnostic execs (issue #2, {@code unattributedExec=true}).</b> The counters say <em>how many</em>
 * probes were lost, not <em>which</em>. With the option on, each dropped probe is also recorded into one
 * of four diagnostic stores, written at shutdown as vanilla jacoco execs a report can open:
 * <ul>
 *   <li>{@code _startup.exec} — no test store had existed yet (application start-up, warm-up);</li>
 *   <li>{@code _unattributed.exec} — tests had run, but none was active;</li>
 *   <li>{@code _ambiguous.exec} — two or more tests were active;</li>
 *   <li>{@code _single-active.exec} — exactly one test was active (the probe is counted in that test's
 *       {@code droppedProbes}, but its coverage is not added to that test's exec).</li>
 * </ul>
 * Together with the per-test execs these cover every probe that fired on an instrumented class: the
 * union equals the whole-run aggregate. The diagnostic stores are not registry stores, so they never
 * count as active tests.
 */
public final class DropAttributor {
    public static final String STARTUP = "_startup";
    public static final String UNATTRIBUTED = "_unattributed";
    public static final String AMBIGUOUS = "_ambiguous";
    public static final String SINGLE_ACTIVE = "_single-active";

    private final TestStoreRegistry registry;
    private final Metrics metrics;
    private final boolean captureProbes;
    private final TestStore startup;
    private final TestStore unattributed;
    private final TestStore ambiguous;
    private final TestStore singleActive;

    public DropAttributor(TestStoreRegistry registry, Metrics metrics) {
        this(registry, metrics, false);
    }

    /** @param captureProbes record dropped probes into the diagnostic stores ({@code unattributedExec}). */
    public DropAttributor(TestStoreRegistry registry, Metrics metrics, boolean captureProbes) {
        this.registry = registry;
        this.metrics = metrics;
        this.captureProbes = captureProbes;
        long now = System.currentTimeMillis();
        this.startup = new TestStore(STARTUP, now, null);
        this.unattributed = new TestStore(UNATTRIBUTED, now, null);
        this.ambiguous = new TestStore(AMBIGUOUS, now, null);
        this.singleActive = new TestStore(SINGLE_ACTIVE, now, null);
    }

    /** Count-only attribution (kept for callers that have no probe identity). */
    public void attribute() {
        attribute(null, 0L, -1);
    }

    /** Attribute one dropped probe; with {@code captureProbes} also record it in a diagnostic store. */
    public void attribute(Class<?> clazz, long classId, int probeId) {
        Collection<TestStore> active = registry.activeSnapshot();
        int n = active.size();
        TestStore sink;
        if (n == 0) {
            metrics.unattributedDrops.incrementAndGet();
            sink = registry.hasEverHadStore() ? unattributed : startup;
        } else if (n > 1) {
            metrics.ambiguousDrops.incrementAndGet();
            sink = ambiguous;
        } else {
            // Exactly one active test: unambiguous, attribute exactly.
            for (TestStore s : active) {
                s.recordDrop();
            }
            sink = singleActive;
        }
        if (captureProbes && clazz != null && probeId >= 0) {
            String name = clazz.getName().replace('.', '/');
            sink.record(classId, name, probeId, CoverageBridge.probeCount(name, probeId));
        }
    }

    public boolean capturesProbes() { return captureProbes; }

    /** The diagnostic store for {@code name} (one of the constants above), for tests and writers. */
    public TestStore diagnosticStore(String name) {
        if (STARTUP.equals(name)) return startup;
        if (UNATTRIBUTED.equals(name)) return unattributed;
        if (AMBIGUOUS.equals(name)) return ambiguous;
        if (SINGLE_ACTIVE.equals(name)) return singleActive;
        throw new IllegalArgumentException(name);
    }

    /** Write each non-empty diagnostic store as {@code <name>.exec} (shutdown). No-op when capture is off. */
    public void writeDiagnostics(ExecWriter writer, Path dir, long nowMillis) throws Exception {
        if (!captureProbes) return;
        for (TestStore s : new TestStore[] {startup, unattributed, ambiguous, singleActive}) {
            if (s.classCount() > 0) writer.writeExecFile(dir, s, nowMillis);
        }
    }

    /** True for the file names {@link #writeDiagnostics} produces (they are not tests). */
    public static boolean isDiagnosticExec(String fileName) {
        return fileName.equals(STARTUP + ".exec") || fileName.equals(UNATTRIBUTED + ".exec")
                || fileName.equals(AMBIGUOUS + ".exec") || fileName.equals(SINGLE_ACTIVE + ".exec");
    }
}
