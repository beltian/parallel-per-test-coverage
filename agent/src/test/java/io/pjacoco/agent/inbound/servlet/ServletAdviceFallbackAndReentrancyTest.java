package io.pjacoco.agent.inbound.servlet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.inbound.servlet.foreign.ForeignRequestWrappers;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import io.pjacoco.agent.trace.BraveTestIdSource;
import io.pjacoco.agent.trace.OtelTestIdSource;
import io.pjacoco.agent.trace.TestIdSource;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for unregistered tracer-key baggage fallback, tracer-mode boundary guards,
 * re-entrant FilterChain/HttpServlet frame management, and non-public HttpServletRequestWrapper
 * header reflection.
 */
class ServletAdviceFallbackAndReentrancyTest {

    private static final List<TestIdSource> DEFAULT_TRACE_SOURCES =
            Arrays.<TestIdSource>asList(new OtelTestIdSource(), new BraveTestIdSource());

    @AfterEach
    void reset() {
        ServletAdvice.deactivate();
        ServletAdvice.registry = null;
        ServletAdvice.metrics = null;
        ServletAdvice.log = null;
        ServletAdvice.traceSources = DEFAULT_TRACE_SOURCES;
        ServletAdvice.resetWarnGuardForTest();
    }

    private static TestStoreRegistry reg(
            Path dir, Metrics metrics, boolean lenient, boolean traceKeyAutoCreate) {
        final AtomicLong clock = new AtomicLong(1L);
        return new TestStoreRegistry(
                dir, new ExecWriter(), metrics, new AgentLog(),
                lenient, 100, new java.util.function.LongSupplier() {
                    public long getAsLong() { return clock.get(); }
                }, traceKeyAutoCreate);
    }

    private static HttpServletRequest reqWith(String... kv) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        for (int i = 0; i < kv.length; i += 2) {
            when(req.getHeader(kv[i])).thenReturn(kv[i + 1]);
        }
        return req;
    }

    private static TestIdSource constantSource(final String value) {
        return new TestIdSource() {
            public String currentKey() { return value; }
        };
    }

    // 1. traceKeyAutoCreate=false + strict + active tracer + registered baggage (all 3 header styles)
    @Test
    void strictUnregisteredTracerKeyFallsBackToAllThreeBaggageHeaders(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_W3C", null, null);
        r.start("T_FIELD", null, null);
        r.start("T_LEGACY", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.singletonList(constantSource("brave-trace-111"));

        ServletAdvice.activate(reqWith("baggage", "test.id=T_W3C"));
        assertSame(r.peek("T_W3C"), CoverageContext.get());
        ServletAdvice.deactivate();

        ServletAdvice.activate(reqWith("test.id", "T_FIELD"));
        assertSame(r.peek("T_FIELD"), CoverageContext.get());
        ServletAdvice.deactivate();

        ServletAdvice.activate(reqWith("baggage-test.id", "T_LEGACY"));
        assertSame(r.peek("T_LEGACY"), CoverageContext.get());
        ServletAdvice.deactivate();

        assertEquals(0L, metrics.rejectedUnregistered.get(), "unregistered tracer key must not record rejection");
        assertEquals(3L, metrics.fallbackActivations.get());
        assertEquals(1L, metrics.testIdFromW3cBaggage.get());
        assertEquals(1L, metrics.testIdFromFieldHeader.get());
        assertEquals(1L, metrics.testIdFromLegacyFieldHeader.get());
    }

    // 2. traceKeyAutoCreate=false + lenient + active tracer + baggage test.id -> creates baggage store, NOT tracer store
    @Test
    void lenientUnregisteredTracerKeyFallsBackToBaggageWithoutCreatingTraceStore(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ true, /* traceKeyAutoCreate= */ false);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.singletonList(constantSource("brave-trace-222"));

        ServletAdvice.activate(reqWith("test.id", "T_LENIENT"));

        assertNotNull(r.peek("T_LENIENT"), "baggage testId store must be created in lenient mode");
        assertSame(r.peek("T_LENIENT"), CoverageContext.get());
        assertNull(r.peek("brave-trace-222"), "random tracer key must not hijack lenient mode");
        assertEquals(1L, metrics.fallbackActivations.get());
    }

    // 3. traceKeyAutoCreate=false + strict + pre-registered tracer key -> tracer key wins, fallbackActivations=0
    @Test
    void strictPreRegisteredTracerKeyTakesPrecedenceOverBaggage(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("trace-pre-registered", null, null);
        r.start("T_BAG", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.singletonList(constantSource("trace-pre-registered"));

        ServletAdvice.activate(reqWith("baggage", "test.id=T_BAG"));

        assertSame(r.peek("trace-pre-registered"), CoverageContext.get());
        assertEquals(0L, metrics.fallbackActivations.get());
    }

    // 4. traceKeyAutoCreate=false + strict + unregistered tracer key + NO baggage -> missingTestIdInbound=1, rejected=0
    @Test
    void strictUnregisteredTracerKeyWithNoBaggageCountsAsMissingTestId(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("ACTIVE_TEST", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.singletonList(constantSource("brave-healthcheck-trace"));

        ServletAdvice.activate(reqWith());

        assertNull(CoverageContext.get());
        assertEquals(0L, metrics.rejectedUnregistered.get());
        assertEquals(1L, metrics.missingTestIdInbound.get());
    }

    // 5. traceKeyAutoCreate=false + lenient + unregistered tracer key + NO baggage -> no random traceId store
    @Test
    void lenientUnregisteredTracerKeyWithNoBaggageDoesNotCreateTraceStore(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ true, /* traceKeyAutoCreate= */ false);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.singletonList(constantSource("brave-untagged-trace"));

        ServletAdvice.activate(reqWith());

        assertNull(r.peek("brave-untagged-trace"), "traceKeyAutoCreate=false must not auto-create traceId store");
        assertNull(CoverageContext.get());
    }

    // 6. traceKeyAutoCreate=false + strict + unregistered baggage across nested filters -> rejected=1, fallback=1, missing=0
    @Test
    void strictUnregisteredBaggageThroughNestedChainCountsOnce(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_OTHER", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.singletonList(constantSource("brave-trace-333"));

        HttpServletRequest req = reqWith("test.id", "GHOST");
        ServletAdvice.enterFilterChain(req);
        ServletAdvice.enterFilterChain(req);
        ServletAdvice.enterServlet(req);
        assertNull(CoverageContext.get());
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();

        assertEquals(1L, metrics.rejectedUnregistered.get());
        assertEquals(1L, metrics.fallbackActivations.get());
        assertEquals(0L, metrics.missingTestIdInbound.get());
    }

    // 7. C2 scenario: strict + unregistered baggage at outer filter + pre-registered tracer opened mid-chain -> binds at servlet
    @Test
    void strictMidChainPreRegisteredTracerKeyNotBlockedByEarlierUnregisteredBaggage(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("trace-mid-chain", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;

        final AtomicReference<String> currentTrace = new AtomicReference<String>(null);
        ServletAdvice.traceSources = Collections.<TestIdSource>singletonList(new TestIdSource() {
            public String currentKey() { return currentTrace.get(); }
        });

        HttpServletRequest req = reqWith("test.id", "GHOST");
        ServletAdvice.enterFilterChain(req);                // before ObservationFilter: tracer=null, GHOST rejected
        assertNull(CoverageContext.get());
        currentTrace.set("trace-mid-chain");                // ObservationFilter opens Brave scope
        ServletAdvice.enterFilterChain(req);
        ServletAdvice.enterServlet(req);                    // must re-check tracer and bind pre-registered store
        assertSame(r.peek("trace-mid-chain"), CoverageContext.get());
        ServletAdvice.exitRequest();
        assertSame(r.peek("trace-mid-chain"), CoverageContext.get(), "still active for outer filter post-processing");
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());
        assertEquals(1L, metrics.rejectedUnregistered.get(), "baggage evaluated only once");
        assertEquals(0L, metrics.missingTestIdInbound.get());
    }

    // 8. traceKeyAutoCreate=true + pre-bound CoverageContext (OtelAttachAdvice simulation) + null OtelTestIdSource + baggage
    @Test
    void tracerModePreservesPreBoundScopeWeaveContextWithoutBaggageOverwrite(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ true);
        r.start("T_BAG", null, null);
        TestStore otelStore = r.forCoverageKey("otel-shaded-trace-999");
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList(); // simulates no unshaded OTel API on app CP

        CoverageContext.set(otelStore);                     // OtelAttachAdvice already bound this thread
        HttpServletRequest req = reqWith("baggage", "test.id=T_BAG");
        ServletAdvice.enterFilterChain(req);
        ServletAdvice.enterServlet(req);
        assertSame(otelStore, CoverageContext.get(), "OtelAttachAdvice store must not be overwritten by baggage");
        ServletAdvice.exitRequest();
        assertSame(otelStore, CoverageContext.get());
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());
        assertEquals(0L, metrics.fallbackActivations.get());
    }

    // 9. traceKeyAutoCreate=true + FilterChain entry before ObservationFilter + baggage header -> no split coverage
    @Test
    void tracerModeFilterChainDefersBaggageSoMidChainScopeWeaveOwnsRequestWithoutSplit(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ true, /* traceKeyAutoCreate= */ true);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        final AtomicReference<String> currentTrace = new AtomicReference<String>(null);
        ServletAdvice.traceSources = Collections.<TestIdSource>singletonList(new TestIdSource() {
            public String currentKey() { return currentTrace.get(); }
        });

        HttpServletRequest req = reqWith("baggage", "test.id=T_BAG");
        ServletAdvice.enterFilterChain(req);                // outermost filter entry BEFORE ServerHttpObservationFilter
        assertNull(CoverageContext.get(), "must not bind baggage before ObservationFilter in tracer mode");
        assertNull(r.peek("T_BAG"), "must not create baggage store at FilterChain entry in tracer mode");

        // Simulate ServerHttpObservationFilter opening Brave scope -> BraveScopeEnterAdvice binds trace store
        currentTrace.set("brave-trace-444");
        TestStore traceStore = r.forCoverageKey("brave-trace-444");
        CoverageContext.set(traceStore);

        ServletAdvice.enterFilterChain(req);                // JwtAuthenticationFilter
        assertSame(traceStore, CoverageContext.get());
        ServletAdvice.enterServlet(req);                    // DispatcherServlet
        assertSame(traceStore, CoverageContext.get());
        ServletAdvice.exitRequest();                        // DispatcherServlet exit must NOT clear context
        assertSame(traceStore, CoverageContext.get(), "post-servlet filter must retain trace store");
        ServletAdvice.exitRequest();                        // inner filter exit
        CoverageContext.clear();                            // BraveScopeCloseAdvice restores previous (null)
        ServletAdvice.exitRequest();                        // outermost filter exit

        assertNull(CoverageContext.get());
        assertEquals(0L, metrics.fallbackActivations.get());
        assertEquals(0L, metrics.missingTestIdInbound.get());
    }

    // 10. traceKeyAutoCreate=true + no tracer + FilterChain -> Servlet -> REQ-MM-006 enforced
    @Test
    void tracerModeWithoutTracerFallsBackAtServletAndEnforcesReqMm006(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ true);
        r.start("T_REG", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        // Registered baggage binds at servlet
        HttpServletRequest okReq = reqWith("test.id", "T_REG");
        ServletAdvice.enterFilterChain(okReq);
        assertNull(CoverageContext.get());
        ServletAdvice.enterServlet(okReq);
        assertSame(r.peek("T_REG"), CoverageContext.get());
        ServletAdvice.exitRequest();
        assertSame(r.peek("T_REG"), CoverageContext.get());
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());

        // Unregistered baggage must NOT auto-create (REQ-MM-006)
        HttpServletRequest ghostReq = reqWith("test.id", "GHOST");
        ServletAdvice.enterFilterChain(ghostReq);
        ServletAdvice.enterServlet(ghostReq);
        assertNull(CoverageContext.get());
        assertNull(r.peek("GHOST"));
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();

        assertEquals(1L, metrics.rejectedUnregistered.get());
        assertEquals(0L, metrics.missingTestIdInbound.get());
    }

    // 11. traceKeyAutoCreate=true + no tracer + early 401 filter with baggage -> no false missingTestIdInbound
    @Test
    void tracerModeEarlyFilterExitWithBaggageDoesNotEmitFalseMissingTestId(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ true);
        r.start("T_REG", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        HttpServletRequest req = reqWith("baggage", "test.id=T_REG");
        ServletAdvice.enterFilterChain(req);
        // Filter returns 401 early without invoking servlet
        ServletAdvice.exitRequest();

        assertEquals(0L, metrics.missingTestIdInbound.get(), "baggage was never evaluated -> no false missing signal");
    }

    // 12. Nested FilterChain x3 -> Servlet -> Servlet exit keeps context for outer filter post-processing
    @Test
    void nestedFilterChainPreservesContextUntilOutermostExit(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_FILTER", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        HttpServletRequest req = reqWith("baggage", "test.id=T_FILTER");
        ServletAdvice.enterFilterChain(req);                // depth 1
        assertSame(r.peek("T_FILTER"), CoverageContext.get());
        ServletAdvice.enterFilterChain(req);                // depth 2
        ServletAdvice.enterFilterChain(req);                // depth 3
        ServletAdvice.enterServlet(req);                    // depth 4
        assertSame(r.peek("T_FILTER"), CoverageContext.get());

        ServletAdvice.exitRequest();                        // depth 4 -> 3 (servlet exited)
        assertSame(r.peek("T_FILTER"), CoverageContext.get(), "outer filter post-processing must stay bound");
        ServletAdvice.exitRequest();                        // depth 3 -> 2
        assertSame(r.peek("T_FILTER"), CoverageContext.get());
        ServletAdvice.exitRequest();                        // depth 2 -> 1
        assertSame(r.peek("T_FILTER"), CoverageContext.get());
        ServletAdvice.exitRequest();                        // depth 1 -> 0 (outermost exit)
        assertNull(CoverageContext.get(), "outermost exit must clear CoverageContext");
        assertEquals(1L, metrics.fallbackActivations.get(), "baggage activated only once across nested chain");
    }

    // 13. Untagged request across 5 nested filters -> missingTestIdInbound=1; early 401 filter activates & counts missing
    @Test
    void untaggedNestedFiltersCountMissingOnceAndEarlyFilter401Activates(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_401", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        // Untagged request across 5 nested filters + servlet -> missingTestIdInbound == 1
        HttpServletRequest untagged = reqWith();
        for (int i = 0; i < 5; i++) ServletAdvice.enterFilterChain(untagged);
        ServletAdvice.enterServlet(untagged);
        for (int i = 0; i < 6; i++) ServletAdvice.exitRequest();
        assertEquals(1L, metrics.missingTestIdInbound.get());

        // Untagged early 401 filter (servlet never invoked) -> missingTestIdInbound increments once more
        ServletAdvice.enterFilterChain(untagged);
        ServletAdvice.exitRequest();
        assertEquals(2L, metrics.missingTestIdInbound.get());

        // Tagged early 401 filter (servlet never invoked) -> activates store during filter
        HttpServletRequest tagged = reqWith("test.id", "T_401");
        ServletAdvice.enterFilterChain(tagged);
        assertSame(r.peek("T_401"), CoverageContext.get());
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());
        assertEquals(2L, metrics.missingTestIdInbound.get());
    }

    // 14. Unbalanced exitRequest (frame == null) and sequential thread reuse stay clean
    @Test
    void unbalancedExitAndSequentialThreadReuseStayClean(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_SEQ", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        // Unbalanced exit with stale context clears safely
        CoverageContext.set(r.peek("T_SEQ"));
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());

        // Request 1: tagged
        HttpServletRequest req1 = reqWith("baggage", "test.id=T_SEQ");
        ServletAdvice.enterFilterChain(req1);
        ServletAdvice.enterServlet(req1);
        assertSame(r.peek("T_SEQ"), CoverageContext.get());
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());

        // Request 2 on same thread: untagged -> must NOT inherit T_SEQ
        HttpServletRequest req2 = reqWith();
        ServletAdvice.enterFilterChain(req2);
        assertNull(CoverageContext.get());
        ServletAdvice.enterServlet(req2);
        assertNull(CoverageContext.get());
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());
        assertEquals(1L, metrics.missingTestIdInbound.get());

        // Request 3: throwing TestIdSource + throwing request.getHeader() must keep depth balanced
        ServletAdvice.traceSources = Collections.<TestIdSource>singletonList(new TestIdSource() {
            public String currentKey() { throw new RuntimeException("boom source"); }
        });
        HttpServletRequest throwingReq = mock(HttpServletRequest.class);
        when(throwingReq.getHeader(org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new RuntimeException("boom header"));
        ServletAdvice.enterFilterChain(throwingReq);
        ServletAdvice.enterServlet(throwingReq);
        ServletAdvice.exitRequest();
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());

        // Request 4 on same thread after throwing request: FRAME must be clean so T_SEQ activates
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();
        ServletAdvice.enterFilterChain(req1);
        assertSame(r.peek("T_SEQ"), CoverageContext.get());
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());
    }

    // 15. MockMvc-style pre-bound CoverageContext through enterFilterChain -> enterServlet -> exitRequest
    @Test
    void mockMvcPreBoundContextEmitsNoMissingSignal(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_MVC", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        TestStore store = r.peek("T_MVC");
        CoverageContext.set(store);
        HttpServletRequest req = reqWith();
        ServletAdvice.enterFilterChain(req);
        assertSame(store, CoverageContext.get());
        ServletAdvice.enterServlet(req);
        assertSame(store, CoverageContext.get());
        ServletAdvice.exitRequest();
        assertSame(store, CoverageContext.get());
        // Outermost exit unconditionally clears CoverageContext (2026-06-19-deactivate-clear-semantics.md).
        ServletAdvice.exitRequest();
        assertNull(CoverageContext.get());
        assertEquals(0L, metrics.missingTestIdInbound.get());
    }

    // 16. Foreign-package package-private & anonymous HttpServletRequestWrapper + plain Object safety
    @Test
    void packagePrivateAndAnonymousRequestWrappersResolveHeadersSafely(@TempDir Path dir) {
        Metrics metrics = new Metrics();
        TestStoreRegistry r = reg(dir, metrics, /* lenient= */ false, /* traceKeyAutoCreate= */ false);
        r.start("T_ANON", null, null);
        r.start("T_PKG", null, null);
        ServletAdvice.registry = r;
        ServletAdvice.metrics = metrics;
        ServletAdvice.traceSources = Collections.<TestIdSource>emptyList();

        HttpServletRequest delegate = mock(HttpServletRequest.class);
        Map<String, String> pkgHeaders = new HashMap<String, String>();
        pkgHeaders.put("test.id", "T_PKG");
        HttpServletRequest pkgWrapper = ForeignRequestWrappers.packagePrivate(delegate, pkgHeaders);
        ServletAdvice.activate(pkgWrapper);
        assertSame(r.peek("T_PKG"), CoverageContext.get(),
                "foreign package-private HttpServletRequestWrapper must resolve getHeader via public interface");
        ServletAdvice.deactivate();

        Map<String, String> anonHeaders = new HashMap<String, String>();
        anonHeaders.put("test.id", "T_ANON");
        HttpServletRequest anonymousWrapper = ForeignRequestWrappers.anonymous(delegate, anonHeaders);
        ServletAdvice.activate(anonymousWrapper);
        assertSame(r.peek("T_ANON"), CoverageContext.get(),
                "foreign anonymous HttpServletRequestWrapper must resolve getHeader via public interface");
        ServletAdvice.deactivate();

        // Plain Object (null bootstrap classloader) must not throw
        ServletAdvice.activate(new Object());
        assertNull(CoverageContext.get());
    }
}
