package io.pjacoco.agent.store;

import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** testId -&gt; TestStore lifecycle: start/stop, strict/lenient, retry overwrite, count cap, partial dump. */
public final class TestStoreRegistry {
    private final Path outputDir;
    private final ExecWriter writer;
    private final Metrics metrics;
    private final AgentLog log;
    private final boolean lenient;
    private final int maxStores;
    private final LongSupplier clock;
    private final boolean traceKeyAutoCreate;
    private final long inFlightGuardMillis;
    private volatile String commitSha;
    /** Set once the first test store of this JVM is created (start-up vs. between-tests drops, issue #2). */
    private volatile boolean everHadStore;

    private final ConcurrentHashMap<String, TestStore> stores = new ConcurrentHashMap<String, TestStore>();
    private final ConcurrentHashMap<String, Integer> retryCounts = new ConcurrentHashMap<String, Integer>();

    /** Upper bound on remembered evicted keys (issue #1/#4). ~100 bytes per entry. */
    static final int MAX_KEY_HISTORY = 100000;

    /** Keys whose store was flushed and removed (reaper evict, cap evict, stop) in this JVM, so a store
     *  recreated for the same key continues it: its exec is merged into the existing file instead of
     *  overwriting it (issue #1) and its sidecar carries the generation/flush history (issue #4).
     *  An explicit control-plane {@link #start} forgets the key (fresh test = overwrite, as before).
     *  Guarded by {@code this}. */
    private final LinkedHashMap<String, KeyHistory> keyHistory =
            new LinkedHashMap<String, KeyHistory>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, KeyHistory> eldest) {
                    return size() > MAX_KEY_HISTORY;
                }
            };

    private static final class KeyHistory {
        final int generation;
        final int flushCount;
        final long firstProbeAtMillis;
        final long lastProbeAtMillis;
        final String keySource;

        KeyHistory(TestStore s) {
            this.generation = s.generation();
            this.flushCount = s.flushCount();
            this.firstProbeAtMillis = s.firstProbeAtMillis();
            this.lastProbeAtMillis = s.lastProbeAtMillis();
            this.keySource = s.keySource();
        }
    }

    public TestStoreRegistry(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                             boolean lenient, int maxStores, LongSupplier clock) {
        this(outputDir, writer, metrics, log, lenient, maxStores, clock, false);
    }

    public TestStoreRegistry(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                             boolean lenient, int maxStores, LongSupplier clock,
                             boolean traceKeyAutoCreate) {
        this(outputDir, writer, metrics, log, lenient, maxStores, clock, traceKeyAutoCreate, 0L);
    }

    public TestStoreRegistry(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                             boolean lenient, int maxStores, LongSupplier clock,
                             boolean traceKeyAutoCreate, long inFlightGuardMillis) {
        this.outputDir = outputDir;
        this.writer = writer;
        this.metrics = metrics;
        this.log = log;
        this.lenient = lenient;
        this.maxStores = maxStores;
        this.clock = clock;
        this.traceKeyAutoCreate = traceKeyAutoCreate;
        this.inFlightGuardMillis = inFlightGuardMillis;
    }

    /** Control-plane start: a fresh test lifecycle (a re-start of a known testId overwrites, as before). */
    public synchronized void start(String testId, String shardId, String commitSha) {
        start(testId, shardId, commitSha, "control", false);
    }

    private void start(String testId, String shardId, String commitSha, String source, boolean continuation) {
        if (commitSha != null) this.commitSha = commitSha;
        boolean isRetry = stores.containsKey(testId);
        TestStore store = continuation ? newContinuedStore(testId, shardId) : newFreshStore(testId, shardId);
        store.addKeySource(source);
        everHadStore = true;
        if (isRetry) {
            Integer prev = retryCounts.get(testId);
            int n = (prev == null ? 0 : prev) + 1;
            retryCounts.put(testId, n);
            for (int i = 0; i < n; i++) store.incrementRetry();
            metrics.retriesOverwritten.incrementAndGet();
            log.warn("retry", "retry overwrite testId=" + testId + " retryCount=" + n);
        }
        stores.put(testId, store);
        enforceCap();
    }

    /** Data-plane lookup (called once per request at activation). Strict: null if unregistered. */
    public TestStore active(String testId) {
        return active(testId, null);
    }

    /** As {@link #active(String)}, recording how the key arrived ({@code source}, nullable) on the store. */
    public TestStore active(String testId, String source) {
        TestStore s = stores.get(testId);
        if (s != null) {
            s.addKeySource(source);
            return s;
        }
        if (lenient) {
            return lenientCreate(testId, source);
        }
        metrics.rejectedUnregistered.incrementAndGet();
        log.warn("unregistered", "request for unregistered testId=" + testId + " (strict mode, not recorded)");
        return null;
    }

    /** Non-removing, side-effect-free lookup (for the empty-store guard in CoverageControl). */
    public TestStore peek(String testId) {
        return stores.get(testId);
    }

    /** Snapshot of currently-active stores (safe to iterate after return). Used by DropAttributor. */
    public Collection<TestStore> activeSnapshot() { return new ArrayList<TestStore>(stores.values()); }
    /** True once any test store has been created in this JVM. */
    public boolean hasEverHadStore() { return everHadStore; }
    /** True if any test store is currently active (collection window open). */
    public boolean hasActive() { return !stores.isEmpty(); }

    /**
     * Tracer-mode lookup: if {@code traceKeyAutoCreate} is enabled and the key is not yet registered,
     * lazily creates and registers a store (via {@link #start}) then returns it. If the flag is off,
     * delegates to {@link #active} (existing strict/lenient behavior, may return null).
     */
    public synchronized TestStore forCoverageKey(String key) {
        return forCoverageKey(key, null);
    }

    /** As {@link #forCoverageKey(String)}, recording how the key arrived ({@code source}, nullable). An
     *  auto-created store for a key evicted earlier in this JVM continues it (issue #1). */
    public synchronized TestStore forCoverageKey(String key, String source) {
        if (traceKeyAutoCreate) {
            TestStore s = stores.get(key);
            if (s == null) {
                start(key, null, null, source, true);
                return peek(key);
            }
            s.addKeySource(source);
            return s;
        }
        return active(key, source);
    }

    private synchronized TestStore lenientCreate(String testId, String source) {
        TestStore s = stores.get(testId);
        if (s == null) {
            s = newContinuedStore(testId, null);
            stores.put(testId, s);
            everHadStore = true;
        }
        s.addKeySource(source);
        return s;
    }

    /** Fresh lifecycle: forget any earlier generation of the key. Guarded by {@code this}. */
    private TestStore newFreshStore(String testId, String shardId) {
        keyHistory.remove(testId);
        return new TestStore(testId, clock.getAsLong(), shardId);
    }

    /** Continue an evicted key if one is remembered. Guarded by {@code this}. */
    private TestStore newContinuedStore(String testId, String shardId) {
        TestStore store = new TestStore(testId, clock.getAsLong(), shardId);
        KeyHistory h = keyHistory.remove(testId);
        if (h != null) {
            store.continueFrom(h.generation + 1, h.flushCount, h.firstProbeAtMillis, h.lastProbeAtMillis,
                    h.keySource);
        }
        return store;
    }

    /** Remember a store that was flushed and removed so a later store for its key continues it. */
    private void remember(TestStore s) {
        if (s != null) keyHistory.put(s.testId(), new KeyHistory(s));
    }

    /** Remove a store WITHOUT flushing (empty-store guard: an activation that recorded nothing). */
    public synchronized void discard(String testId) {
        stores.remove(testId);
    }

    public synchronized void stop(String testId, String result) {
        StopResult closed = closeForStop(testId, result);
        if (closed == null) {
            log.warn("stop-missing", "stop for unknown testId=" + testId);
            return;
        }
        persistClosed(closed, true, true);
        markStopCompleted();
    }

    /** Close store and return snapshot for serialization. Removes from registry. */
    public synchronized StopResult closeForStop(String testId, String result) {
        TestStore store = stores.remove(testId);
        if (store == null) {
            return null;
        }
        // Not remembered here: only a store whose exec reached disk (persistClosed) can be continued.
        // An earlier generation that is already on disk is still remembered, so a later recreate of the
        // key merges into that file instead of overwriting it.
        if (store.flushCount() > 0) remember(store);
        boolean wasEmpty = store.classCount() == 0 && store.droppedProbes() == 0;
        return new StopResult(store, testId, result, wasEmpty);
    }

    /** Optional disk persist after close (exec + sidecar if configured). */
    public synchronized void persistClosed(StopResult closed, boolean writeExec, boolean writeSidecar) {
        if (closed.wasEmpty()) {
            return;
        }
        long stoppedAt = clock.getAsLong();
        try {
            if (writeExec) {
                writer.writeExecFile(outputDir, closed.snapshot(), stoppedAt);
            }
            if (writeSidecar) {
                writer.writeSidecarFile(outputDir, closed.snapshot(), closed.result(), commitSha,
                        stoppedAt, "complete");
            }
            if (writeExec) remember(closed.snapshot());   // its exec is on disk now: a recreate continues it
        } catch (Exception e) {
            metrics.swallowedExceptions.incrementAndGet();
            log.warn("flush-error", "persist failed testId=" + closed.testId() + ": " + e);
        }
    }

    /** Immutable snapshot returned when a store is closed for stop. */
    public static final class StopResult {
        private final TestStore snapshot;
        private final String testId;
        private final String result;
        private final boolean wasEmpty;

        public StopResult(TestStore snapshot, String testId, String result, boolean wasEmpty) {
            this.snapshot = snapshot;
            this.testId = testId;
            this.result = result;
            this.wasEmpty = wasEmpty;
        }

        public TestStore snapshot() { return snapshot; }
        public String testId() { return testId; }
        public String result() { return result; }
        public boolean wasEmpty() { return wasEmpty; }
    }

    /** Increment tests-completed counter after a control-plane stop (binary or text). */
    public void markStopCompleted() {
        metrics.testsCompleted.incrementAndGet();
    }

    /** Race-safe stop: under the registry lock, remove then re-read droppedProbes; discard only a
     *  truly empty store (no class probes AND no attributed drops), else flush so the loss is visible. */
    public synchronized void stopUnlessEmpty(String testId, String result) {
        TestStore s = stores.remove(testId);
        if (s == null) {
            log.warn("stop-missing", "stopUnlessEmpty for unknown testId=" + testId);
            return;
        }
        if (s.classCount() == 0 && s.droppedProbes() == 0) {
            return;                                  // truly empty -> discard (no garbage file)
        }
        flush(s, result, "complete");
        remember(s);
        metrics.testsCompleted.incrementAndGet();
    }

    /** Called from the shutdown hook for any un-stopped stores. */
    public synchronized void dumpRemainingAsPartial() {
        for (Iterator<Map.Entry<String, TestStore>> it = stores.entrySet().iterator(); it.hasNext(); ) {
            TestStore s = it.next().getValue();
            it.remove();
            flush(s, null, "partial");
            metrics.partialDumps.incrementAndGet();
        }
    }

    // ---- Reaper cooperator accessors (package-visible) --------------------------------

    /** Returns a snapshot of the current store map for the reaper to iterate safely. */
    synchronized Map<String, TestStore> snapshotStores() {
        return new LinkedHashMap<String, TestStore>(stores);
    }

    /**
     * Flush a store by key without removing it from the map (grace-period: store is kept alive
     * so late writes after flush are still captured until eviction).
     * Cap-race no-op: if the store has already been removed, silently returns.
     */
    synchronized void flushStore(String key) {
        TestStore s = stores.get(key);
        if (s == null) return;
        flush(s, null, "idle");
    }

    /** Remove a store by key WITHOUT flushing (called by reaper after final flush-on-evict). */
    synchronized void evictWithoutFlush(String key) {
        remember(stores.remove(key));
    }

    // ---- internal -----------------------------------------------------------------

    private void enforceCap() {
        while (stores.size() > maxStores) {
            String victim = null; long oldestActivity = Long.MAX_VALUE; long victimStart = Long.MAX_VALUE;
            for (Map.Entry<String, TestStore> e : stores.entrySet()) {
                long la = e.getValue().lastActivityMillis();
                long st = e.getValue().startedAtMillis();
                // idle-first; deterministic tie-break: older lastActivity, then older start, then key
                if (la < oldestActivity
                        || (la == oldestActivity && st < victimStart)
                        || (la == oldestActivity && st == victimStart && (victim == null || e.getKey().compareTo(victim) < 0))) {
                    oldestActivity = la; victimStart = st; victim = e.getKey();
                }
            }
            if (victim == null) break;
            TestStore s = stores.remove(victim);
            if (inFlightGuardMillis > 0 && clock.getAsLong() - oldestActivity < inFlightGuardMillis) {
                metrics.evictedInFlightTraces.incrementAndGet();
                log.warn("cap", "store cap " + maxStores + " forced in-flight eviction key=" + victim);
            } else {
                log.warn("cap", "store cap " + maxStores + " exceeded; evicting idle key=" + victim + " as partial");
            }
            flush(s, null, "partial");
            remember(s);
            metrics.partialDumps.incrementAndGet();
        }
    }

    private void flush(TestStore s, String result, String status) {
        try {
            writer.write(outputDir, s, result, commitSha, clock.getAsLong(), status);
        } catch (Exception e) {
            metrics.swallowedExceptions.incrementAndGet();
            log.warn("flush-error", "flush failed testId=" + s.testId() + ": " + e);
        }
    }
}
