package io.pjacoco.agent.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issues #2 and #5 with the REAL shaded agent in a child JVM ({@code sample.messaging.PocChild}):
 * a Kafka listener on its own thread is attributed to the test named in the record header, and the
 * probes no test received land in {@code _startup / _single-active / _unattributed .exec}.
 */
@Tag("e2e")
class PocAttributionForkedE2E {

    private static final String P = "sample/messaging/PocChild$";

    private static Set<String> classes(Path exec) throws Exception {
        ExecFileLoader l = new ExecFileLoader();
        l.load(exec.toFile());
        Set<String> names = new HashSet<String>();
        for (ExecutionData d : l.getExecutionDataStore().getContents()) {
            if (d.hasHits()) names.add(d.getName());
        }
        return names;
    }

    /** Library jars and the fixtures; the agent's own classes come only from the -javaagent jar. */
    private static String childClasspath() {
        StringBuilder cp = new StringBuilder();
        for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String n = e.replace('\\', '/');
            boolean agentOwn = n.contains("/agent/build/classes/java/main") || n.contains("/agent/build/classes/java/test")
                    || n.contains("/agent/build/resources/") || n.endsWith("pjacoco-agent.jar");
            if (agentOwn) continue;
            if (cp.length() > 0) cp.append(File.pathSeparator);
            cp.append(e);
        }
        return cp.toString();
    }

    @Test
    void headerAttributionAndDiagnosticExecs(@TempDir Path tmp) throws Exception {
        String agentJar = System.getProperty("pjacoco.shadedJar");
        assertTrue(agentJar != null && new File(agentJar).isFile(),
                "pjacoco.shadedJar must point at the built agent jar, got: " + agentJar);
        Path out = tmp.resolve("cov");
        File log = tmp.resolve("child.log").toFile();
        List<String> cmd = new ArrayList<String>();
        cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        cmd.add("-javaagent:" + agentJar + "=port=0,destfile=" + out
                + ",includes=sample.messaging.PocChild*,unattributedExec=true,testKeyHeader=X-Test-Id");
        cmd.add("-cp");
        cmd.add(childClasspath());
        cmd.add("sample.messaging.PocChild");
        Process child = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).start();
        boolean exited;
        try {
            exited = child.waitFor(60, TimeUnit.SECONDS);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        String text = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        assertTrue(exited && child.exitValue() == 0 && text.contains("CHILD_DONE"), text);

        Set<String> test = classes(out.resolve("KafkaIT#order.exec"));
        assertTrue(test.contains(P + "ConsumeWork"), "listener thread attributed via header: " + test + "\n" + text);
        assertFalse(test.contains(P + "OrphanWork"), "a context-less thread is not credited to the test");
        assertFalse(test.contains(P + "StartupWork"));

        assertTrue(classes(diagnostic(out, "_startup")).contains(P + "StartupWork"), text);
        assertTrue(classes(diagnostic(out, "_single-active")).contains(P + "OrphanWork"), text);
        assertTrue(classes(diagnostic(out, "_unattributed")).contains(P + "BetweenWork"), text);
        assertTrue(Files.isRegularFile(out.resolve("KafkaIT#order.json")), "sidecar next to the test exec");
        assertFalse(Files.exists(out.resolve("_startup.exec")), "diagnostics stay out of the per-test directory");
    }

    /** The one {@code _diagnostics/<name>-<pid>.exec} the child process wrote for {@code name}. */
    private static Path diagnostic(Path out, String name) throws Exception {
        Path dir = out.resolve("_diagnostics");
        List<Path> found = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(dir, name + "-*.exec")) {
            for (Path f : files) found.add(f);
        }
        assertEquals(1, found.size(), name + " diagnostics in " + dir + ": " + found);
        return found.get(0);
    }
}
