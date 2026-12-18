package io.pjacoco.agent.inbound.servlet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import io.pjacoco.agent.trace.CoverageKeyResolver;
import io.pjacoco.agent.trace.TestIdSource;
import io.pjacoco.agent.trace.TraceScopeBridge;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import javax.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Issue #5: an explicit {@code testKeyHeader} beats the tracer's trace id and survives tracer scopes. */
class TestKeyHeaderTest {
    private final List<TestIdSource> originalSources = ServletAdvice.traceSources;

    @AfterEach
    void reset() {
        ServletAdvice.registry = null;
        ServletAdvice.testKeyHeader = null;
        ServletAdvice.traceSources = originalSources;
        CoverageContext.clear();
    }

    private static TestStoreRegistry reg(Path dir, boolean traceKeyAutoCreate) {
        return new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 100, () -> 0L, traceKeyAutoCreate);
    }

    private static TestIdSource fixedTrace(final String traceId) {
        return new TestIdSource() {
            public String currentKey() { return traceId; }
            public String sourceName() { return "otel"; }
        };
    }

    @Test
    void headerWinsOverTraceIdAndIsPinned(@TempDir Path dir) {
        TestStoreRegistry r = reg(dir, true);
        r.start("OrderIT#create", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.testKeyHeader = "X-Test-Id";
        ServletAdvice.traceSources = Collections.singletonList(fixedTrace("4bf92f3577b34da6a3ce929d0e0e4736"));
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Test-Id")).thenReturn(" OrderIT#create ");

        ServletAdvice.activate(req);
        assertEquals("OrderIT#create", CoverageContext.get().testId());
        assertTrue(CoverageContext.isPinned());
        assertNull(r.peek("4bf92f3577b34da6a3ce929d0e0e4736"), "no trace store created");

        // A tracer scope opened while handling the request cannot replace the pinned test.
        TraceScopeBridge bridge = new TraceScopeBridge(r, new CoverageKeyResolver(Collections.<TestIdSource>emptyList()));
        Object scope = new Object();
        bridge.onScopeEnter("4bf92f3577b34da6a3ce929d0e0e4736", scope);
        assertEquals("OrderIT#create", CoverageContext.get().testId());
        bridge.onScopeExit(scope);
        assertEquals("OrderIT#create", CoverageContext.get().testId());

        ServletAdvice.deactivate();
        assertNull(CoverageContext.get());
        assertFalse(CoverageContext.isPinned());
    }

    @Test
    void withoutTheHeaderTheTraceIdIsUsedAsBefore(@TempDir Path dir) {
        TestStoreRegistry r = reg(dir, true);
        ServletAdvice.registry = r;
        ServletAdvice.testKeyHeader = "X-Test-Id";
        ServletAdvice.traceSources = Collections.singletonList(fixedTrace("abc"));
        HttpServletRequest req = mock(HttpServletRequest.class);
        ServletAdvice.activate(req);
        TestStore s = CoverageContext.get();
        assertEquals("abc", s.testId());
        assertFalse(CoverageContext.isPinned());
        assertEquals("otel", s.keySource());
    }

    @Test
    void headerKeyFollowsTheRegistryContract(@TempDir Path dir) {
        // strict registry, test not started: the header value is not invented as a test (REQ-MM-006)
        TestStoreRegistry r = reg(dir, true);
        ServletAdvice.registry = r;
        ServletAdvice.testKeyHeader = "X-Test-Id";
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Test-Id")).thenReturn("NotStarted");
        ServletAdvice.activate(req);
        assertNull(CoverageContext.get());
        assertNull(r.peek("NotStarted"));
    }

    @Test
    void optionOffIgnoresTheHeader(@TempDir Path dir) {
        TestStoreRegistry r = reg(dir, true);
        r.start("T", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Test-Id")).thenReturn("T");
        ServletAdvice.activate(req);
        assertNull(CoverageContext.get());
    }

    @Test
    void refusedHeaderKeyBlocksTheTracerInsteadOfFallingThrough(@TempDir Path dir) {
        // Review of PR #6: strict registry + traceKeyAutoCreate + an active tracer. The request names a
        // test that was never started; before the fix it fell through and auto-created a trace exec.
        TestStoreRegistry r = reg(dir, true);
        Metrics m = new Metrics();
        ServletAdvice.registry = r;
        ServletAdvice.metrics = m;
        ServletAdvice.testKeyHeader = "X-Test-Id";
        ServletAdvice.traceSources = Collections.singletonList(fixedTrace("4bf92f3577b34da6a3ce929d0e0e4736"));
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Test-Id")).thenReturn("NotStarted");
        try {
            ServletAdvice.activate(req);
            assertNull(CoverageContext.get(), "no store for the refused key");
            assertTrue(CoverageContext.isPinned(), "blocked: pinned with no store");
            assertNull(r.peek("4bf92f3577b34da6a3ce929d0e0e4736"), "tracer path not taken");

            // A tracer scope inside the request cannot open a trace store either, and its exit keeps the block.
            TraceScopeBridge bridge = new TraceScopeBridge(r, new CoverageKeyResolver(Collections.<TestIdSource>emptyList()));
            Object scope = new Object();
            bridge.onScopeEnter("4bf92f3577b34da6a3ce929d0e0e4736", scope);
            assertNull(CoverageContext.get());
            assertNull(r.peek("4bf92f3577b34da6a3ce929d0e0e4736"));
            bridge.onScopeExit(scope);
            assertTrue(CoverageContext.isPinned());

            ServletAdvice.deactivate();
            assertFalse(CoverageContext.isPinned(), "the next request on this thread starts clean");
        } finally {
            ServletAdvice.metrics = null;
        }
    }

    @Test
    void pathLikeHeaderKeyIsRefusedEvenInLenientMode(@TempDir Path dir) {
        TestStoreRegistry r = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                /*lenient*/ true, 100, () -> 0L, true);
        Metrics m = new Metrics();
        ServletAdvice.registry = r;
        ServletAdvice.metrics = m;
        ServletAdvice.testKeyHeader = "X-Test-Id";
        ServletAdvice.traceSources = Collections.singletonList(fixedTrace("abc"));
        try {
            for (String bad : new String[] {"../../etc/evil", "a/b", "a\\b", "..", "x\u0000y"}) {
                HttpServletRequest req = mock(HttpServletRequest.class);
                when(req.getHeader("X-Test-Id")).thenReturn(bad);
                ServletAdvice.activate(req);
                assertNull(CoverageContext.get(), bad);
                assertNull(r.peek(bad), bad);
                assertNull(r.peek("abc"), "blocked, not handed to the tracer: " + bad);
                ServletAdvice.deactivate();
            }
            assertEquals(5, m.unsafeTestKeys.get());
        } finally {
            ServletAdvice.metrics = null;
        }
    }

    @Test
    void pathLikeBaggageKeyIsIgnored(@TempDir Path dir) {
        TestStoreRegistry r = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                /*lenient*/ true, 100, () -> 0L, false);
        ServletAdvice.registry = r;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("test.id")).thenReturn("../outside");
        ServletAdvice.activate(req);
        assertNull(CoverageContext.get());
        assertNull(r.peek("../outside"));
    }
}
