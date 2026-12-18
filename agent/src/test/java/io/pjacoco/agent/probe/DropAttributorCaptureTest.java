package io.pjacoco.agent.probe;

import static org.junit.jupiter.api.Assertions.*;

import io.pjacoco.agent.AgentOptions;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.AggregateWriter;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #2: with {@code unattributedExec=true} the probes that reach no test are kept in diagnostic
 * execs, split by why they were lost, instead of only being counted.
 */
class DropAttributorCaptureTest {

    private static final String A = "io/pjacoco/agent/probe/WarmupTarget";

    private static TestStoreRegistry reg(Path dir) {
        AtomicLong clock = new AtomicLong(0);
        return new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 100, clock::get, false);
    }

    private static boolean[] probes(Path exec, long classId) throws Exception {
        ExecFileLoader l = new ExecFileLoader();
        l.load(exec.toFile());
        return l.getExecutionDataStore().get(classId).getProbes();
    }

    @Test
    void dropsAreSplitByCategoryAndWritten(@TempDir Path dir) throws Exception {
        TestStoreRegistry reg = reg(dir);
        Metrics m = new Metrics();
        DropAttributor a = new DropAttributor(reg, m, true);
        CoverageBridge.setTotalProbeCount(A, 4);

        a.attribute(WarmupTarget.class, 11L, 0);          // before any test: start-up
        reg.start("t1", null, null);
        a.attribute(WarmupTarget.class, 11L, 1);          // one test active
        reg.start("t2", null, null);
        a.attribute(WarmupTarget.class, 11L, 2);          // two tests active
        reg.stop("t1", "passed");
        reg.stop("t2", "passed");
        a.attribute(WarmupTarget.class, 11L, 3);          // between tests

        assertEquals(1, m.ambiguousDrops.get());
        assertEquals(2, m.unattributedDrops.get());

        a.writeDiagnostics(new ExecWriter(), dir, 1L);
        Path d = dir.resolve("_diagnostics");
        String jvm = "-" + DropAttributor.jvmToken() + ".exec";
        assertTrue(probes(d.resolve("_startup" + jvm), 11L)[0]);
        assertTrue(probes(d.resolve("_single-active" + jvm), 11L)[1]);
        assertTrue(probes(d.resolve("_ambiguous" + jvm), 11L)[2]);
        assertTrue(probes(d.resolve("_unattributed" + jvm), 11L)[3]);
        assertEquals(4, probes(d.resolve("_startup" + jvm), 11L).length, "probe array uses the class's real size");
        try (java.util.stream.Stream<Path> top = Files.list(dir)) {
            assertTrue(top.noneMatch(p -> p.getFileName().toString().startsWith("_startup")),
                    "nothing diagnostic in the test exec directory");
        }
    }

    @Test
    void aTestNamedLikeADiagnosticIsNotOverwritten(@TempDir Path dir) throws Exception {
        TestStoreRegistry reg = reg(dir);
        DropAttributor a = new DropAttributor(reg, new Metrics(), true);
        CoverageBridge.setTotalProbeCount(A, 4);
        reg.start("_startup", null, null);                // a user test that happens to use the name
        reg.active("_startup").record(11L, A, 3, 4);
        reg.stop("_startup", "passed");
        a.attribute(WarmupTarget.class, 11L, 0);         // between tests -> diagnostic
        a.writeDiagnostics(new ExecWriter(), dir, 1L);
        boolean[] mine = probes(dir.resolve("_startup.exec"), 11L);
        assertTrue(mine[3]);
        assertFalse(mine[0], "the diagnostic exec went to _diagnostics/, not over the test's exec");
    }

    @Test
    void offByDefaultAndCountersUnchanged(@TempDir Path dir) throws Exception {
        assertFalse(AgentOptions.parse("").unattributedExec());
        assertTrue(AgentOptions.parse("unattributedExec=true").unattributedExec());
        TestStoreRegistry reg = reg(dir);
        Metrics m = new Metrics();
        DropAttributor a = new DropAttributor(reg, m);
        a.attribute(WarmupTarget.class, 11L, 0);
        assertEquals(1, m.unattributedDrops.get());
        a.writeDiagnostics(new ExecWriter(), dir, 1L);
        assertFalse(Files.exists(dir.resolve("_diagnostics")));
        assertEquals(0, a.diagnosticStore(DropAttributor.STARTUP).classCount());
    }

    @Test
    void diagnosticStoresNeverCountAsActiveTests(@TempDir Path dir) {
        TestStoreRegistry reg = reg(dir);
        DropAttributor a = new DropAttributor(reg, new Metrics(), true);
        a.attribute(WarmupTarget.class, 11L, 0);
        assertFalse(reg.hasActive());
        assertNull(reg.peek(DropAttributor.STARTUP));
        assertNull(reg.peek(a.diagnosticStore(DropAttributor.STARTUP).testId()));
    }

    @Test
    void singleActiveDropStillCountedOnThatTest(@TempDir Path dir) {
        TestStoreRegistry reg = reg(dir);
        DropAttributor a = new DropAttributor(reg, new Metrics(), true);
        reg.start("t1", null, null);
        a.attribute(WarmupTarget.class, 11L, 0);
        TestStore t1 = reg.peek("t1");
        assertEquals(1, t1.droppedProbes());
        assertEquals(0, t1.classCount(), "coverage stays out of the test's own exec");
    }

    @Test
    void bridgeNullStorePathFeedsTheAttributor(@TempDir Path dir) {
        TestStoreRegistry reg = reg(dir);
        DropAttributor a = new DropAttributor(reg, new Metrics(), true);
        CoverageBridge.bindAttributor(a);
        try {
            io.pjacoco.agent.context.CoverageContext.clear();
            CoverageBridge.recordCoverage(WarmupTarget.class, 12L, 0);
            assertEquals(1, a.diagnosticStore(DropAttributor.STARTUP).classCount());
        } finally {
            CoverageBridge.bindAttributor(null);
        }
    }

    @Test
    void diagnosticExecNamesAreRecognised() {
        assertTrue(DropAttributor.isDiagnosticExec("_unattributed.exec"));
        assertTrue(DropAttributor.isDiagnosticExec("_unattributed-12345.exec"));
        assertTrue(DropAttributor.isDiagnosticExec("_single-active-12345.exec"));
        assertTrue(DropAttributor.isDiagnosticExec("_startup-1-0a1b2c3d.exec"));
        // re-review of PR #6: in containers every JVM can be pid 1, so the name carries a per-JVM nonce too
        String token = DropAttributor.jvmToken();
        assertTrue(token.startsWith(AggregateWriter.pidToken() + "-"), token);
        assertTrue(token.substring(AggregateWriter.pidToken().length() + 1).matches("[0-9a-f]{8}"), token);
        assertTrue(DropAttributor.isDiagnosticExec("_startup-" + DropAttributor.jvmToken() + ".exec"));
        assertFalse(DropAttributor.isDiagnosticExec("_unattributed-.exec"));
        assertFalse(DropAttributor.isDiagnosticExec("_unattributed.json"));
        assertFalse(DropAttributor.isDiagnosticExec("my_test.exec"));
    }
}
