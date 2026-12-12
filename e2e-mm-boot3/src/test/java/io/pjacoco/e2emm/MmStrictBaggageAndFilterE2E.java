package io.pjacoco.e2emm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.IMethodCoverage;
import org.jacoco.core.data.ExecutionDataReader;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.data.SessionInfoStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Real-world Boot 3 + {@code micrometer-tracing-bridge-brave} E2E in default strict mode
 * ({@code traceKeyAutoCreate=false}, {@code autoRegister=false}):
 * <ol>
 *   <li>Verifies that even when Brave opens an active trace scope ({@code ServerHttpObservationFilter}),
 *       unregistered Brave trace IDs fall through to W3C {@code baggage} / {@code test.id} field
 *       headers instead of being dropped in strict mode ({@code rejected=0}).</li>
 *   <li>Verifies that {@code FilterChain#doFilter} weaving attributes pre-filter, controller,
 *       post-filter, and early-401 filter short-circuit code ({@code AuthHeaderFilter}) to the
 *       registered per-test store.</li>
 * </ol>
 */
class MmStrictBaggageAndFilterE2E {

    private static final Pattern TOMCAT_PORT_LOG = Pattern.compile("Tomcat started on port\\D*(\\d+)");
    private static final Pattern CONTROL_PORT_LOG = Pattern.compile("control endpoint on 127\\.0\\.0\\.1:(\\d+)");
    private static final Pattern REJECTED_SUMMARY = Pattern.compile("rejected=(\\d+)");
    private static final Pattern FALLBACK_SUMMARY = Pattern.compile("fallbackActivations=(\\d+)");
    private static final Pattern MISSING_SUMMARY = Pattern.compile("missingTestIdInbound=(\\d+)");
    private static final Pattern REQUEST_TRACE_ID = Pattern.compile("requestTraceId=([0-9a-f]+)");

    @Test
    @DisplayName("Boot 3 + bridge-brave strict mode: baggage/field header falls back from unregistered Brave traceId and covers AuthHeaderFilter pre/post + early 401")
    void strictModeWithActiveBraveCoversFilterPrePostControllerAndEarly401() throws Exception {
        File log = Files.createTempFile("mm-strict-filter", ".log").toFile();
        Path destDir = Files.createTempDirectory("mm-strict-filter-dest-");
        Process app = startStrictApp(log, destDir);
        try {
            int controlPort = awaitPatternFromLog(app, log, CONTROL_PORT_LOG, 60);
            int appPort = awaitPatternFromLog(app, log, TOMCAT_PORT_LOG, 60);

            // 1. Authenticated 200 via W3C baggage: covers pre-filter, controller, and post-filter.
            postControl(controlPort, "/__coverage__/test/start?testId=T_AUTH_OK");
            HttpResponse<String> okResp = get(
                    "http://127.0.0.1:" + appPort + "/secured/ping",
                    "baggage", "test.id=T_AUTH_OK",
                    "X-Auth", "valid-token");
            postControl(controlPort, "/__coverage__/test/stop?testId=T_AUTH_OK&result=passed");

            assertEquals(200, okResp.statusCode(), "authenticated request must return 200");
            assertTrue(REQUEST_TRACE_ID.matcher(okResp.body()).find(),
                    "Brave tracer must be actively creating a hex traceId on this app: " + okResp.body());

            // 2. Unauthenticated 401 via Brave/Micrometer field header (test.id): filter short-circuits
            //    before DispatcherServlet — early-401 branch must still be attributed to T_AUTH_401.
            postControl(controlPort, "/__coverage__/test/start?testId=T_AUTH_401");
            HttpResponse<String> deniedResp = get(
                    "http://127.0.0.1:" + appPort + "/secured/ping",
                    "test.id", "T_AUTH_401");
            postControl(controlPort, "/__coverage__/test/stop?testId=T_AUTH_401&result=passed");

            assertEquals(401, deniedResp.statusCode(), "unauthenticated /secured/ping must return 401");

            shutdownGracefully(app);

            // Verify zero strict rejections, exact fallback count, and zero missing test.id signals.
            String fullLog = Files.readString(log.toPath(), StandardCharsets.UTF_8);
            Matcher rej = REJECTED_SUMMARY.matcher(fullLog);
            assertTrue(rej.find(), "agent shutdown summary must appear in log:\n" + fullLog);
            assertEquals("0", rej.group(1),
                    "unregistered Brave traceId must not be counted as strict rejection:\n" + fullLog);
            Matcher fb = FALLBACK_SUMMARY.matcher(fullLog);
            assertTrue(fb.find(), "fallbackActivations must appear in log:\n" + fullLog);
            assertEquals("2", fb.group(1), "both requests must activate via baggage fallback:\n" + fullLog);
            Matcher miss = MISSING_SUMMARY.matcher(fullLog);
            assertTrue(miss.find(), "missingTestIdInbound must appear in log:\n" + fullLog);
            assertEquals("0", miss.group(1), "no missingTestIdInbound expected:\n" + fullLog);

            // Verify T_AUTH_OK.exec covers AuthHeaderFilter pre+post AND SpikeController + SyncWorker.
            Path okExec = destDir.resolve("T_AUTH_OK.exec");
            assertTrue(Files.exists(okExec), "T_AUTH_OK.exec must exist: " + okExec);
            assertMethodCovered(okExec, "spike/AuthHeaderFilter", "markPreFilter", true);
            assertMethodCovered(okExec, "spike/AuthHeaderFilter", "markPostFilter", true);
            assertMethodCovered(okExec, "spike/AuthHeaderFilter", "markRejected", false);
            assertMethodCovered(okExec, "spike/SpikeController", "securedPing", true);
            assertMethodCovered(okExec, "spike/SyncWorker", "work", true);

            // Verify T_AUTH_401.exec covers AuthHeaderFilter.markRejected AND NOT SpikeController.securedPing.
            Path deniedExec = destDir.resolve("T_AUTH_401.exec");
            assertTrue(Files.exists(deniedExec), "T_AUTH_401.exec must exist even when servlet never ran: " + deniedExec);
            assertMethodCovered(deniedExec, "spike/AuthHeaderFilter", "markRejected", true);
            assertMethodCovered(deniedExec, "spike/AuthHeaderFilter", "markPreFilter", false);
            assertMethodCovered(deniedExec, "spike/AuthHeaderFilter", "markPostFilter", false);
            assertMethodCovered(deniedExec, "spike/SpikeController", "securedPing", false);
        } finally {
            terminate(app);
            deleteRecursively(destDir);
            log.delete();
        }
    }

    private static Process startStrictApp(File log, Path destDir) throws IOException {
        // Default strict mode: traceKeyAutoCreate=false, autoRegister=false, ephemeral control port.
        return new ProcessBuilder(
                javaBin(),
                "-javaagent:" + agentJar() + "=destdir=" + destDir + ",port=0",
                "-jar", bootJar(),
                "--server.port=0")
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start();
    }

    @Test
    @DisplayName("Boot 3 + bridge-brave traceKeyAutoCreate=true: baggage header does not split coverage and AuthHeaderFilter pre/post stay in traceId store")
    void tracerModeWithBaggageHeaderDoesNotSplitFilterAndControllerCoverage() throws Exception {
        File log = Files.createTempFile("mm-tracer-filter", ".log").toFile();
        Path destDir = Files.createTempDirectory("mm-tracer-filter-dest-");
        Process app = new ProcessBuilder(
                javaBin(),
                "-javaagent:" + agentJar() + "=traceKeyAutoCreate=true,autoRegister=true,destdir=" + destDir + ",port=0",
                "-jar", bootJar(),
                "--server.port=0")
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start();
        try {
            int appPort = awaitPatternFromLog(app, log, TOMCAT_PORT_LOG, 60);
            HttpResponse<String> resp = get(
                    "http://127.0.0.1:" + appPort + "/secured/ping",
                    "baggage", "test.id=SHOULD_NOT_SPLIT",
                    "X-Auth", "valid-token");
            assertEquals(200, resp.statusCode(), "authenticated /secured/ping must return 200");
            Matcher tm = REQUEST_TRACE_ID.matcher(resp.body());
            assertTrue(tm.find(), "response must contain Brave traceId: " + resp.body());
            String traceId = tm.group(1);

            shutdownGracefully(app);

            String fullLog = Files.readString(log.toPath(), StandardCharsets.UTF_8);
            Matcher fb = FALLBACK_SUMMARY.matcher(fullLog);
            assertTrue(fb.find(), "agent shutdown summary must appear in log:\n" + fullLog);
            assertEquals("0", fb.group(1),
                    "FilterChain entry must not trigger baggage fallback in traceKeyAutoCreate=true mode:\n" + fullLog);

            assertFalse(Files.exists(destDir.resolve("SHOULD_NOT_SPLIT.exec")),
                    "baggage store must not be created when Brave tracer owns the request");
            Path traceExec = destDir.resolve(traceId + ".exec");
            assertTrue(Files.exists(traceExec), "traceId exec must exist: " + traceExec);
            assertMethodCovered(traceExec, "spike/AuthHeaderFilter", "markPreFilter", true);
            assertMethodCovered(traceExec, "spike/AuthHeaderFilter", "markPostFilter", true);
            assertMethodCovered(traceExec, "spike/SpikeController", "securedPing", true);
        } finally {
            terminate(app);
            deleteRecursively(destDir);
            log.delete();
        }
    }

    private static void postControl(int controlPort, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + controlPort + path))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), "control endpoint failed for " + path + ": " + resp.body());
    }

    private static HttpResponse<String> get(String url, String... headers) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET();
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertMethodCovered(
            Path execFile, String vmName, String methodName, boolean expectedCovered) throws IOException {
        ExecutionDataStore store = readExec(execFile);
        byte[] classBytes = loadClassBytes(vmName);
        CoverageBuilder builder = new CoverageBuilder();
        new Analyzer(store, builder).analyzeClass(classBytes, vmName);
        IClassCoverage cc = builder.getClasses().iterator().next();
        IMethodCoverage target = null;
        for (IMethodCoverage m : cc.getMethods()) {
            if (methodName.equals(m.getName())) {
                target = m;
                break;
            }
        }
        assertNotNull(target, "Method " + methodName + " not found on " + vmName);
        boolean covered = target.getInstructionCounter().getCoveredCount() > 0;
        if (expectedCovered) {
            assertTrue(covered, "Expected " + vmName + "#" + methodName + " to be covered in " + execFile);
        } else {
            assertFalse(covered, "Expected " + vmName + "#" + methodName + " NOT to be covered in " + execFile);
        }
    }

    private static ExecutionDataStore readExec(Path execFile) throws IOException {
        ExecutionDataStore store = new ExecutionDataStore();
        try (InputStream in = Files.newInputStream(execFile)) {
            ExecutionDataReader reader = new ExecutionDataReader(in);
            reader.setSessionInfoVisitor(new SessionInfoStore());
            reader.setExecutionDataVisitor(store);
            reader.read();
        }
        return store;
    }

    private static byte[] loadClassBytes(String vmName) throws IOException {
        String resource = vmName + ".class";
        try (InputStream in = MmStrictBaggageAndFilterE2E.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, "Could not locate class resource: " + resource);
            return in.readAllBytes();
        }
    }

    private static int awaitPatternFromLog(Process proc, File log, Pattern pattern, int timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (log.exists()) {
                String content = Files.readString(log.toPath(), StandardCharsets.UTF_8);
                Matcher m = pattern.matcher(content);
                if (m.find()) {
                    return Integer.parseInt(m.group(1));
                }
            }
            if (!proc.isAlive()) {
                String tail = log.exists() ? Files.readString(log.toPath(), StandardCharsets.UTF_8) : "<no log>";
                fail("Child JVM exited prematurely (code=" + proc.exitValue() + ") before matching "
                        + pattern + ":\n" + tail);
            }
            Thread.sleep(200);
        }
        String tail = log.exists() ? Files.readString(log.toPath(), StandardCharsets.UTF_8) : "<no log>";
        fail("Timed out waiting for " + pattern + " in log:\n" + tail);
        return -1;
    }

    private static void shutdownGracefully(Process proc) throws InterruptedException {
        proc.destroy();
        assertTrue(proc.waitFor(20, TimeUnit.SECONDS), "child JVM did not exit within 20s after SIGTERM");
    }

    private static void terminate(Process proc) {
        if (proc != null && proc.isAlive()) {
            proc.destroyForcibly();
            try { proc.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static String agentJar() {
        String p = System.getProperty("pjacoco.agentJar");
        assertNotNull(p, "pjacoco.agentJar system property must be set by e2e-mm-boot3/build.gradle.kts");
        return p;
    }

    private static String bootJar() {
        String p = System.getProperty("e2emm.bootJar");
        assertNotNull(p, "e2emm.bootJar system property must be set by e2e-mm-boot3/build.gradle.kts");
        return p;
    }
}
