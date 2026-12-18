package io.pjacoco.agent;

import java.util.HashMap;
import java.util.Map;

/** Parses {@code -javaagent:...=k=v,k=v}. Instrumentation-scope opts mirror jacoco; output/session
 *  opts are reinterpreted for the per-test model (see spec §6). */
public final class AgentOptions {
    /** Every option key any accessor below reads. A key outside this set is a typo the user must
     *  hear about: silently ignoring {@code destdirr=/x} sent output to the default {@code coverage/}
     *  with no hint why (BUG-4, 2026-07-27 dogfooding). */
    private static final java.util.Set<String> KNOWN_KEYS = new java.util.HashSet<String>(
            java.util.Arrays.asList(
                    "destdir", "destfile", "autoRegister", "lenient", "address", "port", "maxstores",
                    "commitSha", "incompleteAttributionThreshold", "aggregate", "aggregateFile",
                    "junit4Auto", "traceKeyAutoCreate", "maxTraceMappings",
                    "traceReaperIntervalMillis", "traceIdleFlushMillis", "traceLateWriteGraceMillis",
                    "inFlightGuardMillis", "includes", "excludes", "inclbootstrapclasses",
                    "control", "persistOnStop", "excludeGenerated", "unattributedExec",
                    "testKeyHeader"));

    /** Runtime-generated proxy classes excluded by default ({@code excludeGenerated=true}, issue #3).
     *  They run regardless of which test drives them (or with no clear owner), so instrumenting them
     *  only inflates the per-test attribution denominator. jacoco {@code excludes} syntax. */
    public static final String GENERATED_CLASS_EXCLUDES =
            "*$$SpringCGLIB$$*:*$$EnhancerBySpringCGLIB$$*:*$$FastClassBySpringCGLIB$$*"
            + ":*$$EnhancerByCGLIB$$*:*$HibernateProxy$*";

    private final Map<String, String> raw;
    private final java.util.List<String> parseWarnings;

    private AgentOptions(Map<String, String> raw, java.util.List<String> parseWarnings) {
        this.raw = raw;
        this.parseWarnings = parseWarnings;
    }

    public static AgentOptions parse(String args) {
        Map<String, String> m = new HashMap<String, String>();
        java.util.List<String> warnings = new java.util.ArrayList<String>();
        if (args != null && !args.isEmpty()) {
            for (String pair : args.split(",")) {
                int i = pair.indexOf('=');
                if (i > 0) {
                    String key = pair.substring(0, i).trim();
                    m.put(key, pair.substring(i + 1).trim());
                    if (!KNOWN_KEYS.contains(key)) {
                        warnings.add("unknown option '" + key + "' ignored");
                    }
                } else if (!pair.trim().isEmpty()) {
                    warnings.add("malformed option '" + pair.trim() + "' ignored (expected key=value)");
                }
            }
        }
        return new AgentOptions(m, warnings);
    }

    /** Human-readable warnings for unknown/malformed option tokens; empty when all were understood.
     *  Surfaced by Bootstrap as {@code [pjacoco][WARN]} lines at startup. */
    public java.util.List<String> parseWarnings() {
        return java.util.Collections.unmodifiableList(parseWarnings);
    }

    public static AgentOptions empty() { return parse(null); }

    private String get(String k, String def) {
        String v = raw.get(k);
        return v != null ? v : def;
    }

    // our model (destfile reinterpreted as a directory). `destdir` is the clearer alias (the value is a
    // directory, not a single file as in vanilla jacoco); precedence: non-empty destdir > non-empty
    // destfile > default. An empty alias value (e.g. `destdir=`) is treated as absent. (REQ-U04)
    public String outputDir() {
        String dir = raw.get("destdir");
        if (dir != null && !dir.isEmpty()) return dir;
        String file = raw.get("destfile");
        if (file != null && !file.isEmpty()) return file;
        return "coverage";
    }
    /** Record coverage for a testId that arrives without a prior control-plane start (auto-create its
     *  store). Default false (strict: such requests are ignored). Reads {@code autoRegister};
     *  {@code lenient} is accepted as a legacy alias. */
    public boolean autoRegister() {
        return Boolean.parseBoolean(get("autoRegister", get("lenient", "false")));
    }
    public String controlHost() { return get("address", "127.0.0.1"); }
    public int controlPort()    { return Integer.parseInt(get("port", "6310")); }
    public int maxStores()      { return Integer.parseInt(get("maxstores", "1000")); }
    public String commitSha()   { return raw.get("commitSha"); }
    /** Drop-ratio threshold above which a test's sidecar is flagged {@code incompleteAttribution} (CLS-REQ-009).
     *  ratio = droppedProbes / (droppedProbes + recordedProbes). Default 0.0 = flag on any attributed drop
     *  (backward-compatible); raise it (e.g. 0.05) to suppress minor background-thread noise on the
     *  single-active-test path. Clamped to [0,1]. */
    public double incompleteAttributionThreshold() {
        double t = Double.parseDouble(get("incompleteAttributionThreshold", "0.0"));
        return t < 0.0 ? 0.0 : (t > 1.0 ? 1.0 : t);
    }

    /** Whether to dump the whole-run aggregate {@code .exec} at shutdown. Default true. */
    public boolean aggregate() { return Boolean.parseBoolean(get("aggregate", "true")); }
    /** Aggregate file name (relative to the output dir) or absolute path. Default {@code aggregate.exec}. */
    public String aggregateFile() { return get("aggregateFile", "aggregate.exec"); }
    /** Whether to weave JUnit 4's {@code ParentRunner.runLeaf} for zero-touch activation. Default true. */
    public boolean junit4Auto() { return Boolean.parseBoolean(get("junit4Auto", "true")); }
    /** Auto-create a store for an unregistered coverage key in tracer mode. Default false (strict). */
    public boolean traceKeyAutoCreate() { return Boolean.parseBoolean(get("traceKeyAutoCreate", "false")); }
    /** Bounded cap for the report-time traceId->testId map (REQ-011). Default 100000. */
    public int maxTraceMappings() { return Integer.parseInt(get("maxTraceMappings", "100000")); }
    /** Reaper daemon tick interval in ms. Default 10000. */
    public long traceReaperIntervalMillis() { return Long.parseLong(get("traceReaperIntervalMillis", "10000")); }
    /** Idle threshold before a store is flushed by the reaper (ms). Default 30000. */
    public long traceIdleFlushMillis() { return Long.parseLong(get("traceIdleFlushMillis", "30000")); }
    /** Grace period after idle flush before a store is evicted (ms). Default 10000. */
    public long traceLateWriteGraceMillis() { return Long.parseLong(get("traceLateWriteGraceMillis", "10000")); }
    /** In-flight guard window for the store cap eviction path (ms). Defaults to traceIdleFlushMillis if unset. */
    public long inFlightGuardMillis() { return Long.parseLong(get("inFlightGuardMillis", String.valueOf(traceIdleFlushMillis()))); }

    // passed through to jacoco-core instrumentation
    public String includes()    { return get("includes", "*"); }
    /** Effective excludes: the user's {@code excludes} plus, unless {@code excludeGenerated=false}, the
     *  generated-proxy patterns ({@link #GENERATED_CLASS_EXCLUDES}). The two are joined, so a user value
     *  adds to the defaults instead of silently re-enabling proxy instrumentation. */
    public String excludes() {
        String user = get("excludes", "");
        if (!excludeGenerated()) return user;
        return user.isEmpty() ? GENERATED_CLASS_EXCLUDES : user + ":" + GENERATED_CLASS_EXCLUDES;
    }
    /** The {@code excludes} value exactly as given (empty if unset). */
    public String userExcludes() { return get("excludes", ""); }
    /** Exclude runtime-generated proxies (Spring CGLIB, Hibernate) from instrumentation. Default true. */
    public boolean excludeGenerated() { return Boolean.parseBoolean(get("excludeGenerated", "true")); }

    /** Write probes that no test could be credited with to diagnostic execs at shutdown (issue #2):
     *  {@code _startup} (before the first test store existed), {@code _unattributed} (no test active),
     *  {@code _ambiguous} (2+ tests active), {@code _single-active} (exactly one test active; already
     *  counted in that test's {@code droppedProbes}), each written as
     *  {@code _diagnostics/<name>-<pid>-<nonce>.exec}. Default false. */
    public boolean unattributedExec() { return Boolean.parseBoolean(get("unattributedExec", "false")); }

    /** Name of an HTTP header / Kafka record header / JMS message property / AMQP header whose value is
     *  the testId (issue #5). Wins over the OTel/Brave trace id. Unset (default) = off. */
    public String testKeyHeader() {
        String v = raw.get("testKeyHeader");
        return (v == null || v.trim().isEmpty()) ? null : v.trim();
    }
    /** Whether to instrument JDK runtime classes — those loaded by the bootstrap classloader
     *  (java.*, sun.*) or, on Java 9+, the platform classloader (jdk.*, com.sun.*, java.sql, ...).
     *  Default false. This follows jacoco's {@code inclbootstrapclasses} (which gates the bootstrap
     *  loader) and extends it to the platform loader, because instrumenting either set during premain
     *  aborts the VM — a native JPLIS {@code ASSERTION FAILED} for bootstrap classes, or a JPMS
     *  module-read {@code IllegalAccessError} for platform classes (e.g. com.sun.net.httpserver.HttpServer,
     *  which the agent's own control endpoint uses). Leave false unless you specifically need JDK-class
     *  coverage and accept the risk. */
    public boolean inclBootstrapClasses() { return Boolean.parseBoolean(get("inclbootstrapclasses", "false")); }

    /** Whether to start the loopback control endpoint. Default true (per-test/control-plane consumers).
     *  Set {@code control=false} for pure aggregate/in-process use to avoid the port bind cost and
     *  conflicts entirely. (REQ-U01) */
    public boolean control() { return Boolean.parseBoolean(get("control", "true")); }

    /** Whether {@code POST /__coverage__/test/stop} also writes {@code <testId>.exec} to disk.
     *  Default true for backward compatibility. Query param {@code persist=} overrides per request. */
    public boolean persistOnStop() { return Boolean.parseBoolean(get("persistOnStop", "true")); }
}
