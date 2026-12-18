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
        reg.forCoverageKey("T").record(7L, "com/x/A", 0, 1);
        idleUntilEvicted(reaper, clock);
        assertTrue(Files.exists(dir.resolve("T.exec")));
    }
}
