package io.pjacoco.agent.probe;

import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.AggregateWriter;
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
 * of four diagnostic stores, written at shutdown as vanilla jacoco execs a report can open, under
 * {@code <outputDir>/_diagnostics/} and suffixed with the per-JVM token ({@code -<pid>-<nonce>}), so they can
 * never collide with a test's own exec and several JVMs sharing one output directory keep their own:
 * <ul>
 *   <li>{@code _startup-<pid>-<nonce>.exec} — no test store had existed yet (application start-up, warm-up);</li>
 *   <li>{@code _unattributed-<pid>-<nonce>.exec} — tests had run, but none was active;</li>
 *   <li>{@code _ambiguous-<pid>-<nonce>.exec} — two or more tests were active;</li>
 *   <li>{@code _single-active-<pid>-<nonce>.exec} — exactly one test was active (the probe is counted in that
 *       test's {@code droppedProbes}, but its coverage is not added to that test's exec).</li>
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
    /** Sub-directory of the output directory that holds the diagnostic execs. */
    public static final String DIAGNOSTICS_DIR = "_diagnostics";

    /** {@code <pid>-<nonce>}, fixed for this JVM. The pid alone is not unique where containers share a
     *  coverage volume (each JVM is often pid 1) or a pid is reused, so a random nonce drawn once at
     *  start-up is appended. */
    private static final String JVM_TOKEN = AggregateWriter.pidToken() + "-" + String.format("%08x",
            java.util.concurrent.ThreadLocalRandom.current().nextInt() ^ (int) System.nanoTime()
                    ^ System.identityHashCode(new Object()));

    /** The {@code <pid>-<nonce>} suffix of this JVM's diagnostic execs. */
    public static String jvmToken() { return JVM_TOKEN; }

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
        String jvm = "-" + JVM_TOKEN;
        this.startup = new TestStore(STARTUP + jvm, now, null);
        this.unattributed = new TestStore(UNATTRIBUTED + jvm, now, null);
        this.ambiguous = new TestStore(AMBIGUOUS + jvm, now, null);
        this.singleActive = new TestStore(SINGLE_ACTIVE + jvm, now, null);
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

    /** Write each non-empty diagnostic store as {@code <dir>/_diagnostics/<name>-<pid>-<nonce>.exec} (shutdown).
     *  No-op when capture is off. */
    public void writeDiagnostics(ExecWriter writer, Path dir, long nowMillis) throws Exception {
        if (!captureProbes) return;
        Path diagnostics = diagnosticsDir(dir);
        for (TestStore s : new TestStore[] {startup, unattributed, ambiguous, singleActive}) {
            if (s.classCount() > 0) writer.writeExecFile(diagnostics, s, nowMillis);
        }
    }

    /** Where {@link #writeDiagnostics} puts the diagnostic execs for output directory {@code dir}. */
    public static Path diagnosticsDir(Path dir) { return dir.resolve(DIAGNOSTICS_DIR); }

    /** True for the file names {@link #writeDiagnostics} produces (they are not tests): the per-JVM
     *  names ({@code <name>-<pid>-<nonce>.exec}, or {@code <name>-<pid>.exec} from the previous
     *  build) and, for execs collected by hand from an older agent, the bare names. */
    public static boolean isDiagnosticExec(String fileName) {
        for (String base : new String[] {STARTUP, UNATTRIBUTED, AMBIGUOUS, SINGLE_ACTIVE}) {
            if (fileName.equals(base + ".exec")) return true;
            if (fileName.startsWith(base + "-") && fileName.endsWith(".exec")
                    && fileName.length() > base.length() + 1 + ".exec".length()) return true;
        }
        return false;
    }
}
