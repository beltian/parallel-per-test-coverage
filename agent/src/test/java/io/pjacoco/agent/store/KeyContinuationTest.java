package io.pjacoco.agent.store;

import static org.junit.jupiter.api.Assertions.*;

import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #1: a trace key that comes back after the reaper evicted it must not overwrite the earlier
 * {@code <key>.exec}; the new generation is merged into it. Issue #4: the sidecar records enough
 * (generation, flushCount, keySource, probe times) to place the exec on the test timeline.
 */
class KeyContinuationTest {

    private static TestStoreRegistry reg(Path dir, AtomicLong clock) {
        return new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 1000, clock::get, /*traceKeyAutoCreate*/ true);
    }

    /** Observe, go idle, flush, then evict after grace. */
    private static void idleUntilEvicted(TraceStoreReaper reaper, AtomicLong clock) {
        reaper.tick();
        clock.addAndGet(30000); reaper.tick();
        clock.addAndGet(10000); reaper.tick();
    }

    private static boolean[] probes(Path exec, long classId) throws Exception {
        ExecFileLoader l = new ExecFileLoader();
        l.load(exec.toFile());
        assertNotNull(l.getExecutionDataStore().get(classId), "class " + classId + " in " + exec);
        return l.getExecutionDataStore().get(classId).getProbes();
    }

    @Test
    void keyReturningAfterEvictionIsMergedNotOverwritten(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        TraceStoreReaper reaper = new TraceStoreReaper(reg, clock::get, 30000, 10000);

        reg.forCoverageKey("T", "otel").record(7L, "com/x/A", 0, 3);   // generation 0: A probe 0
        idleUntilEvicted(reaper, clock);
        assertNull(reg.peek("T"), "evicted");

        TestStore second = reg.forCoverageKey("T", "otel");            // same trace comes back
        assertEquals(1, second.generation(), "continues the evicted key");
        second.record(7L, "com/x/A", 2, 3);                            // A probe 2
        second.record(9L, "com/x/B", 0, 1);                            // and a new class B
        idleUntilEvicted(reaper, clock);

        Path exec = dir.resolve("T.exec");
        boolean[] a = probes(exec, 7L);
        assertTrue(a[0], "generation 0 coverage kept");
        assertFalse(a[1]);
        assertTrue(a[2], "generation 1 coverage added");
        assertTrue(probes(exec, 9L)[0], "class only seen in generation 1");

        String json = new String(Files.readAllBytes(dir.resolve("T.json")), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"generation\":1"), json);
        assertTrue(json.contains("\"keySource\":\"otel\""), json);
        assertTrue(json.contains("\"firstProbeAtMillis\":"), json);
        assertTrue(json.contains("\"lastProbeAtMillis\":"), json);
    }

    @Test
    void controlPlaneRestartStillReplacesTheExec(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 1000, clock::get, false);
        reg.start("T", null, null);
        reg.active("T").record(7L, "com/x/A", 0, 2);
        reg.stop("T", "failed");
        reg.start("T", null, null);                                    // retry: a fresh run of the test
        reg.active("T").record(7L, "com/x/A", 1, 2);
        reg.stop("T", "passed");

        boolean[] a = probes(dir.resolve("T.exec"), 7L);
        assertFalse(a[0], "a control-plane restart is a new run, not a continuation");
        assertTrue(a[1]);
    }

    @Test
    void sidecarRecordsFlushCountAndKeySources(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        TraceStoreReaper reaper = new TraceStoreReaper(reg, clock::get, 30000, 10000);
        TestStore s = reg.forCoverageKey("K", "header");
        reg.forCoverageKey("K", "baggage");
        s.record(7L, "com/x/A", 0, 1);
        long before = System.currentTimeMillis();
        idleUntilEvicted(reaper, clock);

        String json = new String(Files.readAllBytes(dir.resolve("K.json")), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"generation\":0"), json);
        assertTrue(json.contains("\"keySource\":\"header,baggage\""), json);
        assertTrue(json.matches("(?s).*\"flushCount\":[1-9].*"), json);
        assertTrue(s.firstProbeAtMillis() > 0 && s.firstProbeAtMillis() <= before);
    }

    @Test
    void corruptOrForeignExistingFileIsReplacedNotFatal(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        TraceStoreReaper reaper = new TraceStoreReaper(reg, clock::get, 30000, 10000);
        reg.forCoverageKey("T").record(7L, "com/x/A", 0, 1);
        idleUntilEvicted(reaper, clock);
        Files.write(dir.resolve("T.exec"), new byte[] {1, 2, 3});       // not an exec any more
        TestStore second = reg.forCoverageKey("T");
        assertEquals(1, second.generation(), "the merge path is the one under test");
        second.record(9L, "com/x/B", 1, 2);
        idleUntilEvicted(reaper, clock);

        // The corrupt file was replaced by a readable exec holding generation 1's coverage.
        assertTrue(probes(dir.resolve("T.exec"), 9L)[1], "generation 1 coverage written");

        // And the key keeps working: the next generation merges into the repaired file.
        reg.forCoverageKey("T").record(9L, "com/x/B", 0, 2);
        idleUntilEvicted(reaper, clock);
        boolean[] b = probes(dir.resolve("T.exec"), 9L);
        assertTrue(b[0] && b[1], "generation 2 merged into the replaced file");
    }

    @Test
    void repeatedGenerationsKeepOneSessionAndTheSidecarDescribesTheMergedExec(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        TraceStoreReaper reaper = new TraceStoreReaper(reg, clock::get, 30000, 10000);
        reg.forCoverageKey("T").record(7L, "com/x/A", 0, 1);           // generation 0: class A
        idleUntilEvicted(reaper, clock);
        reg.forCoverageKey("T").record(9L, "com/x/B", 0, 1);           // generation 1: class B only
        idleUntilEvicted(reaper, clock);
        reg.forCoverageKey("T").record(11L, "com/x/C", 0, 1);          // generation 2: class C only
        idleUntilEvicted(reaper, clock);

        ExecFileLoader l = new ExecFileLoader();
        l.load(dir.resolve("T.exec").toFile());
        assertEquals(1, l.getSessionInfoStore().getInfos().size(), "one session per testId, not one per flush");
        assertEquals(3, l.getExecutionDataStore().getContents().size());

        String json = new String(Files.readAllBytes(dir.resolve("T.json")), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"classCount\":3"), "classCount describes the merged exec: " + json);
    }

    @Test
    void lastProbeTimeNeverPrecedesTheFirst(@TempDir Path dir) throws Exception {
        // The registry clock here is a fake at 0 while firstProbeAtMillis is wall-clock time.
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        TraceStoreReaper reaper = new TraceStoreReaper(reg, clock::get, 30000, 10000);
        TestStore s = reg.forCoverageKey("K");
        s.record(7L, "com/x/A", 0, 1);
        idleUntilEvicted(reaper, clock);
        assertTrue(s.lastProbeAtMillis() >= s.firstProbeAtMillis(),
                s.firstProbeAtMillis() + " > " + s.lastProbeAtMillis());
    }

    @Test
    void aStoreThatNeverReachedDiskIsNotContinued(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        reg.forCoverageKey("K").record(7L, "com/x/A", 0, 1);
        TestStoreRegistry.StopResult closed = reg.closeForStop("K", "passed");  // binary stop, persist=false
        assertNotNull(closed);
        assertFalse(Files.exists(dir.resolve("K.exec")));
        assertEquals(0, reg.forCoverageKey("K").generation(), "nothing on disk to merge into: a fresh generation");

        reg.forCoverageKey("E");                                           // empty: stop writes nothing
        reg.stop("E", "passed");
        assertEquals(0, reg.forCoverageKey("E").generation());
    }

    @Test
    void aStoppedStoreWhoseExecWasWrittenIsContinued(@TempDir Path dir) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        TestStoreRegistry reg = reg(dir, clock);
        reg.forCoverageKey("K").record(7L, "com/x/A", 0, 2);
        reg.stop("K", "passed");
        TestStore again = reg.forCoverageKey("K");
        assertEquals(1, again.generation());
        again.record(7L, "com/x/A", 1, 2);
        reg.stop("K", "passed");
        boolean[] a = probes(dir.resolve("K.exec"), 7L);
        assertTrue(a[0] && a[1]);
    }
}
