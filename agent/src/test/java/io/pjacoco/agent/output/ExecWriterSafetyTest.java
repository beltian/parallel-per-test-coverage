package io.pjacoco.agent.output;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.pjacoco.agent.store.TestStore;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Review of PR #6: the atomic write must keep the usual file mode and never leave the output dir. */
class ExecWriterSafetyTest {

    private static TestStore store(String id) {
        TestStore s = new TestStore(id, 1L, null);
        s.record(7L, "com/x/A", 0, 2);
        return s;
    }

    @Test
    void execAndSidecarGetTheSameModeAsAPlainWrite(@TempDir Path dir) throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path control = dir.resolve("control");
        Files.newOutputStream(control).close();            // what the pre-PR writer produced (umask)
        Set<PosixFilePermission> expected = Files.getPosixFilePermissions(control);
        assertTrue(expected.contains(PosixFilePermission.OTHERS_READ)
                        || expected.contains(PosixFilePermission.GROUP_READ),
                "sanity: this test needs a umask that lets others read, got " + expected);

        new ExecWriter().write(dir, store("T"), "passed", null, 2L);
        assertEquals(expected, Files.getPosixFilePermissions(dir.resolve("T.exec")));
        assertEquals(expected, Files.getPosixFilePermissions(dir.resolve("T.json")));
    }

    @Test
    void noTempFilesAreLeftBehind(@TempDir Path dir) throws Exception {
        new ExecWriter().write(dir, store("T"), "passed", null, 2L);
        new ExecWriter().write(dir, store("T"), "passed", null, 3L);
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(2, files.count(), "only T.exec and T.json");
        }
    }

    @Test
    void testIdThatLeavesTheOutputDirIsRefused(@TempDir Path root) throws Exception {
        Path dir = root.resolve("out");
        Files.createDirectories(dir.resolve("sub"));
        for (String bad : new String[] {"../escaped", "sub/../../escaped", "sub/inner", root.resolve("abs").toString()}) {
            IOException e = assertThrows(IOException.class,
                    () -> new ExecWriter().write(dir, store(bad), "passed", null, 2L), bad);
            assertTrue(e.getMessage().contains("not a plain file name"), e.getMessage());
        }
        assertFalse(Files.exists(root.resolve("escaped.exec")));
        assertFalse(Files.exists(root.resolve("abs.exec")));
        assertFalse(Files.exists(dir.resolve("sub").resolve("inner.exec")));
    }

    @Test
    void ordinaryTestIdsStillWrite(@TempDir Path dir) throws Exception {
        String id = "com.acme.FooTest#bar[1] x=2";
        new ExecWriter().write(dir, store(id), "passed", null, 2L);
        assertTrue(Files.isRegularFile(dir.resolve(id + ".exec")));
        assertTrue(Files.isRegularFile(dir.resolve(id + ".json")));
    }
}
