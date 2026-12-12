package io.pjacoco.agent.inbound.servlet;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.inbound.BaggageParser;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import io.pjacoco.agent.trace.BraveTestIdSource;
import io.pjacoco.agent.trace.CoverageKeyResolver;
import io.pjacoco.agent.trace.OtelTestIdSource;
import io.pjacoco.agent.trace.TestIdSource;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.bytebuddy.asm.Advice;

/**
 * Woven into {@code HttpServlet.service(ServletRequest,ServletResponse)} and coordinated with
 * {@link FilterChainAdvice} (woven into {@code FilterChain.doFilter(ServletRequest,ServletResponse)})
 * via a per-thread re-entrancy {@link RequestFrame}.
 *
 * <p>HTTP headers are read via reflection so the agent carries no javax/jakarta servlet
 * compile/runtime dependency (classloader-safe: a bundled servlet-api would be a different Class
 * than the app's). {@link #activate}/{@link #deactivate} remain direct single-invocation entry
 * points for unit testing; woven advice calls {@link #enterFilterChain}, {@link #enterServlet}, and
 * {@link #exitRequest}.
 *
 * <p>Key resolution order (highest to lowest priority):
 * <ol>
 *   <li>Existing scope-weave context in tracer mode ({@code traceKeyAutoCreate=true} and
 *       {@code CoverageContext.get() != null}, e.g. {@code OtelAttachAdvice} when unshaded
 *       {@code opentelemetry-api} is absent from the app classpath) — preserved as-is.</li>
 *   <li>{@link OtelTestIdSource} / {@link BraveTestIdSource} — in tracer mode uses
 *       {@link TestStoreRegistry#forCoverageKey(String)} (auto-create); in non-tracer mode uses
 *       side-effect-free {@link TestStoreRegistry#peek(String)} and falls through to baggage when
 *       no store is registered for the trace ID.</li>
 *   <li>Local/baggage fallback — reads {@code test.id} from one of three headers, in priority
 *       order: W3C {@code baggage}, Brave/Micrometer {@code test.id} field header, legacy Sleuth
 *       {@code baggage-test.id} field header (REQ-MM-004). Baggage-derived keys always follow
 *       {@link TestStoreRegistry#active(String)} (REQ-MM-006: never auto-created by
 *       {@code traceKeyAutoCreate}).</li>
 * </ol>
 *
 * <p>Outermost {@link #exitRequest()} unconditionally clears {@link CoverageContext} so that
 * thread-pool workers never inherit a previous request's store (REQ-001 thread hygiene;
 * {@code docs/superpowers/decisions/2026-06-19-deactivate-clear-semantics.md}), while inner exits
 * decrement depth and keep {@link CoverageContext} intact for outer filter post-processing.
 */
public final class ServletAdvice {
    /** Bound once by ServletInboundActivator; read by the woven advice. */
    public static volatile TestStoreRegistry registry;

    /**
     * Bound once by ServletInboundActivator; read by the woven advice to count fallback
     * activations (REQ-019).  May be {@code null} in tests that do not need metric assertions.
     */
    public static volatile Metrics metrics;

    /** Bound once by ServletInboundActivator; used for the once-per-JVM missing-test.id WARN. */
    public static volatile AgentLog log;
    private static final AtomicBoolean MISSING_ID_WARNED = new AtomicBoolean(false);
    /** Test-only: reset the once-per-JVM warn guard between integration tests. */
    public static void resetWarnGuardForTest() { MISSING_ID_WARNED.set(false); }

    /**
     * Ordered tracer sources — OTel first, Brave second.  Declared {@code public volatile} so
     * tests can replace the list without subclassing.  In production this list never changes.
     */
    public static volatile List<TestIdSource> traceSources =
            Arrays.<TestIdSource>asList(new OtelTestIdSource(), new BraveTestIdSource());

    /** Per-request-thread re-entrancy frame shared by FilterChain and HttpServlet advice. */
    private static final ThreadLocal<RequestFrame> FRAME = new ThreadLocal<RequestFrame>();

    private static final class RequestFrame {
        int depth;
        boolean activated;
        boolean rejected;
        boolean baggageChecked;
        boolean hadActiveStoreAtEntry;
    }

    private ServletAdvice() {}

    /**
     * Woven entry point for {@code FilterChain#doFilter(ServletRequest,ServletResponse)}.
     * Must remain {@code public static} because ByteBuddy inlines advice into foreign container
     * packages (e.g. Tomcat, Jetty, Undertow, Spring Security).
     */
    public static void enterFilterChain(Object request) {
        enterFrame(request, false);
    }

    /**
     * Woven entry point for {@code HttpServlet#service(ServletRequest,ServletResponse)}.
     * Must remain {@code public static} for ByteBuddy advice inlining into servlet packages.
     */
    public static void enterServlet(Object request) {
        enterFrame(request, true);
    }

    /**
     * Shared woven exit point for both {@code FilterChain#doFilter} and {@code HttpServlet#service}.
     * Must remain {@code public static} for ByteBuddy advice inlining.
     */
    public static void exitRequest() {
        try {
            RequestFrame frame = FRAME.get();
            if (frame == null || frame.depth <= 1) {
                try {
                    if (frame != null
                            && frame.baggageChecked
                            && !frame.activated
                            && !frame.rejected
                            && CoverageContext.get() == null) {
                        TestStoreRegistry reg = registry;
                        if (frame.hadActiveStoreAtEntry || (reg != null && reg.hasActive())) {
                            reportMissingTestId();
                        }
                    }
                } finally {
                    deactivate();
                }
            } else {
                frame.depth--;
            }
        } catch (Throwable ignored) { /* never disturb the app */ }
    }

    private static void enterFrame(Object request, boolean isServlet) {
        try {
            RequestFrame frame = FRAME.get();
            boolean outermost = (frame == null);
            if (outermost) {
                frame = new RequestFrame();
                FRAME.set(frame);
            }
            // Increment depth unconditionally before any early return so enter/exit stay paired.
            frame.depth++;

            TestStoreRegistry reg = registry;
            if (outermost) {
                frame.hadActiveStoreAtEntry = (reg != null && reg.hasActive());
            }
            if (frame.activated) {
                return;
            }
            // Mid-chain scope weave (e.g. BraveScopeEnterAdvice in ServerHttpObservationFilter)
            // already bound a store on this thread: recognize it and short-circuit inner entries.
            if (!outermost && CoverageContext.get() != null) {
                frame.activated = true;
                return;
            }
            // Run resolution only on outermost entry or when reaching HttpServlet.service while
            // still unresolved (avoids per-filter reflection overhead across nested chains).
            if (outermost || isServlet) {
                boolean allowBaggage = isServlet || (reg != null && !reg.isTraceKeyAutoCreate());
                activateInternal(request, allowBaggage, /* reportMissing= */ false, frame);
            }
        } catch (Throwable ignored) { /* never disturb the app */ }
    }

    /** Direct single-invocation activation (preserved for unit/integration tests). */
    public static void activate(Object request) {
        try {
            activateInternal(request, /* allowBaggage= */ true, /* reportMissing= */ true, null);
        } catch (Throwable ignored) { /* never disturb the app */ }
    }

    /** Unconditionally clears {@link CoverageContext} and any thread-local re-entrancy frame. */
    public static void deactivate() {
        try { FRAME.remove(); } catch (Throwable ignored) {}
        try { CoverageContext.clear(); } catch (Throwable ignored) {}
    }

    private static void activateInternal(
            Object request, boolean allowBaggage, boolean reportMissing, RequestFrame frame) {
        TestStoreRegistry reg = registry;
        if (request == null || reg == null) return;

        // 1. In tracer mode, preserve an already-bound scope-weave store (e.g. OtelAttachAdvice
        //    when unshaded opentelemetry-api is absent from the app classpath) rather than falling
        //    back to baggage and overwriting it.
        if (reg.isTraceKeyAutoCreate() && CoverageContext.get() != null) {
            if (frame != null) frame.activated = true;
            return;
        }

        // 2. Try tracer sources first (OTel, Brave).
        String tracerKey = new CoverageKeyResolver(traceSources).resolve();
        if (tracerKey != null) {
            // In tracer mode auto-create via forCoverageKey; in non-tracer mode peek without
            // side effects so unregistered traceIds fall through to baggage headers instead of
            // triggering strict rejections or lenient random-traceId stores.
            TestStore store = reg.isTraceKeyAutoCreate()
                    ? reg.forCoverageKey(tracerKey)
                    : reg.peek(tracerKey);
            if (store != null) {
                CoverageContext.set(store);
                if (frame != null) frame.activated = true;
                return;
            }
        }

        // 3. Fall back to baggage headers (REQ-007 + REQ-MM-004).
        if (allowBaggage && (frame == null || !frame.baggageChecked)) {
            if (frame != null) frame.baggageChecked = true;
            String local = fallbackTestId(request);
            if (local != null) {
                Metrics m = metrics;
                if (m != null) m.fallbackActivations.incrementAndGet();  // REQ-019 불변식: 3종 공통
                // REQ-MM-006: auto-create (traceKeyAutoCreate) is tracer-key-only. A baggage-fallback-derived
                // key always follows the plain registry contract (strict/lenient) via active(key).
                TestStore store = reg.active(local);
                if (store != null) {
                    CoverageContext.set(store);
                    if (frame != null) frame.activated = true;
                } else {
                    if (frame != null) frame.rejected = true;
                }
                return;
            }
        }

        // 4. Unresolved request: preserve pre-existing in-process context (e.g. MockMvc);
        //    otherwise report missing test.id if requested and a collection window is open.
        if (CoverageContext.get() != null) {
            if (frame != null) frame.activated = true;
            return;
        }
        if (reportMissing && reg.hasActive()) {
            reportMissingTestId();
        }
    }

    private static void reportMissingTestId() {
        Metrics mm = metrics;
        if (mm != null) mm.missingTestIdInbound.incrementAndGet();
        if (MISSING_ID_WARNED.compareAndSet(false, true)) {
            String msg = "inbound HTTP request had no test.id (no tracer scope, no 'baggage: test.id') "
                    + "and no active in-process context; its probes are not attributed to any test. "
                    + "For black-box HTTP tests (SpringBootTest RANDOM_PORT + TestRestTemplate/RestAssured) "
                    + "use the out-of-process baggage model. (logged once; see shutdown summary for totals)";
            AgentLog lg = log;
            if (lg != null) lg.warn("missing-test-id", msg);
            else System.err.println("[pjacoco][WARN] " + msg);
        }
    }

    /** 폴백 헤더 순서(REQ-MM-004): W3C baggage → Brave/Micrometer 필드 → legacy Sleuth. */
    static String fallbackTestId(Object request) {
        Method getHeader = resolveGetHeaderMethod(request);
        if (getHeader == null) {
            return null;
        }
        String w3c = BaggageParser.testId(invokeHeader(getHeader, request, "baggage"));
        if (w3c != null) {
            Metrics m = metrics;
            if (m != null) m.testIdFromW3cBaggage.incrementAndGet();
            return w3c;
        }
        String field = trimToNull(invokeHeader(getHeader, request, "test.id"));
        if (field != null) {
            Metrics m = metrics;
            if (m != null) m.testIdFromFieldHeader.incrementAndGet();
            return field;
        }
        String legacy = trimToNull(invokeHeader(getHeader, request, "baggage-test.id"));
        if (legacy != null) {
            Metrics m = metrics;
            if (m != null) m.testIdFromLegacyFieldHeader.incrementAndGet();
            return legacy;
        }
        return null;
    }

    private static String trimToNull(String v) {
        if (v == null) return null;
        String t = v.trim();
        return t.isEmpty() ? null : t;                    // REQ-MM-005: 빈 값은 매치 아님
    }

    /**
     * Per-class cache of the resolved {@code getHeader(String)} method (classloader-GC-safe).
     * Avoids per-request {@code Class.forName}/{@code ClassNotFoundException} overhead across
     * {@code javax} and {@code jakarta} apps while still dispatching through the public servlet
     * interface for non-public/anonymous {@code HttpServletRequestWrapper} subclasses.
     */
    private static final ClassValue<Method> GET_HEADER_CACHE = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return resolveGetHeaderMethodForClass(type);
        }
    };

    private static Method resolveGetHeaderMethod(Object request) {
        if (request == null) return null;
        try {
            return GET_HEADER_CACHE.get(request.getClass());
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method resolveGetHeaderMethodForClass(Class<?> type) {
        try {
            Method ifaceMethod = findServletInterfaceGetHeader(type);
            if (ifaceMethod != null) {
                return ifaceMethod;
            }
            return type.getMethod("getHeader", String.class);
        } catch (Throwable t) {
            return null;   // not an HttpServletRequest / no getHeader(String)
        }
    }

    private static Method findServletInterfaceGetHeader(Class<?> type) {
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            Method m = searchInterfacesForGetHeader(cur.getInterfaces());
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    private static Method searchInterfacesForGetHeader(Class<?>[] interfaces) {
        for (Class<?> iface : interfaces) {
            String name = iface.getName();
            if ("jakarta.servlet.http.HttpServletRequest".equals(name)
                    || "javax.servlet.http.HttpServletRequest".equals(name)) {
                try {
                    return iface.getMethod("getHeader", String.class);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            Method nested = searchInterfacesForGetHeader(iface.getInterfaces());
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static String invokeHeader(Method getHeader, Object request, String name) {
        try {
            Object v = getHeader.invoke(request, name);
            return (v instanceof String) ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void enter(@Advice.Argument(0) Object request) { enterServlet(request); }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    static void exit() { exitRequest(); }
}
