package io.pjacoco.agent.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.app.TargetService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;
import java.util.SortedSet;
import java.util.TreeSet;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.servlet.ServletHandler;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.data.ExecutionDataReader;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.data.SessionInfoStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Real-agent E2E on Jetty 11 ({@code jakarta.servlet.FilterChain}): verifies that pre-filter,
 * servlet, post-filter, and early-401 filter short-circuit probes are all attributed to the
 * request's per-test store.
 */
class FilterChainCoverageJakartaE2E {

    static final int CONTROL_PORT = 6311;
    static final Path COVERAGE = Paths.get("build/coverage-jakarta");
    static final String TARGET_VM = "com/example/app/TargetService";

    static Server server;
    static int appPort;

    public static class AuthProbeFilterJakarta implements Filter {
        private final TargetService svc = new TargetService();

        @Override public void init(FilterConfig filterConfig) {}

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            HttpServletResponse resp = (HttpServletResponse) response;
            if ("deny".equals(req.getHeader("X-Auth"))) {
                svc.classify(-5);                        // line 13: early-return 401 branch
                resp.setStatus(401);
                resp.getWriter().write("denied");
                return;
            }
            if ("throw".equals(req.getHeader("X-Auth"))) {
                svc.classify(0);                         // line 16: throwing filter branch
                throw new RuntimeException("simulated jakarta filter failure");
            }
            svc.greet(true);                             // line 23: pre-filter probe
            chain.doFilter(request, response);           // servlet calls classify(5) -> line 18
            svc.greet(false);                            // line 25: post-filter probe
        }

        @Override public void destroy() {}
    }

    @BeforeAll
    static void startApp() throws Exception {
        server = new Server(0);
        ServletHandler handler = new ServletHandler();
        handler.addFilterWithMapping(AuthProbeFilterJakarta.class, "/filtered/*", EnumSet.of(DispatcherType.REQUEST));
        handler.addServletWithMapping(SampleServletJakarta.class, "/filtered/run");
        server.setHandler(handler);
        server.start();
        appPort = server.getURI().getPort();
    }

    @AfterAll
    static void stopApp() throws Exception {
        if (server != null) server.stop();
    }

    @Test
    void preFilterServletAndPostFilterAllAttributedToSameTestJakarta() throws Exception {
        Path exec = COVERAGE.resolve("FC_JK_OK.exec");
        Files.deleteIfExists(exec);
        int status;
        control("/__coverage__/test/start?testId=FC_JK_OK");
        try {
            status = call("FC_JK_OK", "allow");
        } finally {
            control("/__coverage__/test/stop?testId=FC_JK_OK&result=passed");
        }

        assertEquals(200, status);
        assertTrue(Files.exists(exec), "FC_JK_OK.exec must exist");
        SortedSet<Integer> lines = coveredLines(exec);
        assertTrue(lines.contains(23), "pre-filter line 23 must be covered: " + lines);
        assertTrue(lines.contains(18), "servlet line 18 must be covered: " + lines);
        assertTrue(lines.contains(25), "post-filter line 25 must be covered: " + lines);
        assertFalse(lines.contains(13), "401-only line 13 must not be covered: " + lines);
    }

    @Test
    void early401FilterShortCircuitWithoutServletIsCoveredJakarta() throws Exception {
        Path exec = COVERAGE.resolve("FC_JK_401.exec");
        Files.deleteIfExists(exec);
        int status;
        control("/__coverage__/test/start?testId=FC_JK_401");
        try {
            status = call("FC_JK_401", "deny");
        } finally {
            control("/__coverage__/test/stop?testId=FC_JK_401&result=passed");
        }

        assertEquals(401, status);
        assertTrue(Files.exists(exec), "FC_JK_401.exec must exist even when servlet is never invoked");
        SortedSet<Integer> lines = coveredLines(exec);
        assertTrue(lines.contains(13), "early-401 filter line 13 must be covered: " + lines);
        assertFalse(lines.contains(23), "allow pre-filter line 23 must not be covered on 401: " + lines);
        assertFalse(lines.contains(18), "servlet line 18 must not be covered on 401: " + lines);
        assertFalse(lines.contains(25), "post-filter line 25 must not be covered on 401: " + lines);
    }

    @Test
    void throwingFilterUnwindsFrameAndDoesNotCorruptNextRequestJakarta() throws Exception {
        Path errExec = COVERAGE.resolve("FC_JK_ERR.exec");
        Path nextExec = COVERAGE.resolve("FC_JK_AFTER_ERR.exec");
        Files.deleteIfExists(errExec);
        Files.deleteIfExists(nextExec);

        int errStatus;
        control("/__coverage__/test/start?testId=FC_JK_ERR");
        try {
            errStatus = call("FC_JK_ERR", "throw");
        } finally {
            control("/__coverage__/test/stop?testId=FC_JK_ERR&result=failed");
        }
        assertEquals(500, errStatus);
        assertTrue(Files.exists(errExec), "throwing filter probes must still be recorded");
        assertTrue(coveredLines(errExec).contains(16), "throwing filter branch line 16 must be covered");

        int okStatus;
        control("/__coverage__/test/start?testId=FC_JK_AFTER_ERR");
        try {
            okStatus = call("FC_JK_AFTER_ERR", "allow");
        } finally {
            control("/__coverage__/test/stop?testId=FC_JK_AFTER_ERR&result=passed");
        }
        assertEquals(200, okStatus);
        assertTrue(Files.exists(nextExec), "request after throwing filter must record cleanly");
        SortedSet<Integer> nextLines = coveredLines(nextExec);
        assertTrue(nextLines.contains(23) && nextLines.contains(18) && nextLines.contains(25),
                "post-exception request must cover pre/servlet/post lines: " + nextLines);
        assertFalse(nextLines.contains(16), "must not inherit throwing branch line 16: " + nextLines);
    }

    private static int call(String testId, String authHeader) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + appPort + "/filtered/run?mode=positive").openConnection();
        c.setRequestProperty("baggage", "test.id=" + testId);
        c.setRequestProperty("X-Auth", authHeader);
        int code = c.getResponseCode();
        drain(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        return code;
    }

    private static void control(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + CONTROL_PORT + path).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        try (OutputStream os = c.getOutputStream()) { os.write(new byte[0]); }
        assertEquals(200, c.getResponseCode(), "control call failed: " + path);
        drain(c.getInputStream());
        c.disconnect();
    }

    private static void drain(InputStream in) throws IOException {
        if (in == null) return;
        try {
            byte[] buf = new byte[1024];
            while (in.read(buf) > 0) {}
        } finally {
            in.close();
        }
    }

    private static SortedSet<Integer> coveredLines(Path exec) throws Exception {
        ExecutionDataStore data = new ExecutionDataStore();
        try (InputStream in = Files.newInputStream(exec)) {
            ExecutionDataReader r = new ExecutionDataReader(in);
            r.setExecutionDataVisitor(data);
            r.setSessionInfoVisitor(new SessionInfoStore());
            r.read();
        }
        CoverageBuilder cb = new CoverageBuilder();
        try (InputStream cls = TargetService.class.getClassLoader().getResourceAsStream(TARGET_VM + ".class")) {
            assertNotNull(cls);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = cls.read(buf)) >= 0) out.write(buf, 0, n);
            new Analyzer(data, cb).analyzeClass(out.toByteArray(), TARGET_VM);
        }
        IClassCoverage cc = cb.getClasses().iterator().next();
        SortedSet<Integer> covered = new TreeSet<Integer>();
        for (int line = cc.getFirstLine(); line <= cc.getLastLine(); line++) {
            int s = cc.getLine(line).getStatus();
            if (s == ICounter.FULLY_COVERED || s == ICounter.PARTLY_COVERED) {
                covered.add(line);
            }
        }
        return covered;
    }
}
