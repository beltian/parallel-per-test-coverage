package io.pjacoco.agent.output;

import io.pjacoco.agent.store.ClassProbes;
import io.pjacoco.agent.store.TestStore;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfo;
import org.jacoco.core.data.SessionInfoStore;
import org.jacoco.core.tools.ExecFileLoader;

/** Serializes a TestStore snapshot to a vanilla-format {@code <testId>.exec} + {@code <testId>.json} sidecar. */
public final class ExecWriter {

    /** Drop-ratio above which a store is flagged {@code incompleteAttribution} (CLS-REQ-009). Default 0.0. */
    private final double incompleteAttributionThreshold;

    public ExecWriter() { this(0.0); }

    public ExecWriter(double incompleteAttributionThreshold) {
        this.incompleteAttributionThreshold = incompleteAttributionThreshold;
    }

    /** Serialize store to JaCoCo exec bytes in memory. Does NOT touch disk. */
    public byte[] toExecBytes(TestStore store, long stoppedAtMillis) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        writeExecToStream(baos, store, store.snapshot(), stoppedAtMillis);
        return baos.toByteArray();
    }

    /** Write {@code <testId>.exec}. The file is written to a temp file in the same directory and then
     *  renamed over the target, so a reader never sees a half-written exec. The temp file is created
     *  with the process umask (like a plain {@code Files.newOutputStream}), so the final exec keeps the
     *  usual {@code rw-r--r--} and stays readable by a collector running as another user.
     *
     *  <p>A store that continues an earlier, already-flushed store of the same key
     *  ({@link TestStore#generation()} &gt; 0: the reaper or the cap evicted it and a later probe recreated
     *  it) is OR-merged into the existing file instead of replacing it, so the coverage the predecessor
     *  wrote is kept (issue #1). If the existing file cannot be read (truncated, corrupt, not an exec),
     *  it is replaced by this store's snapshot and a warning is printed, so one bad file never blocks
     *  every later flush of the key. Generation 0 keeps the overwrite semantics (a fresh store's snapshot
     *  is cumulative; a control-plane re-start is a retry that replaces the previous attempt).
     *
     *  @throws IOException if {@code store.testId()} is not a plain file name inside {@code dir} */
    public void writeExecFile(Path dir, TestStore store, long stoppedAtMillis) throws Exception {
        Files.createDirectories(dir);
        store.observeActivity(stoppedAtMillis);
        Path exec = target(dir, store.testId(), ".exec");
        Map<Long, ClassProbes> snap = store.snapshot();
        ExecFileLoader existing = null;
        if (store.generation() > 0 && Files.isRegularFile(exec)) {
            existing = loadOrNull(exec);
        }
        Path tmp = newTempFile(exec.getParent(), store.testId(), ".exec.tmp");
        try {
            OutputStream os = new BufferedOutputStream(Files.newOutputStream(tmp));
            try {
                if (existing != null) {
                    writeMergedToStream(os, existing, store, snap, stoppedAtMillis);
                } else {
                    writeExecToStream(os, store, snap, stoppedAtMillis);
                }
            } finally {
                os.close();
            }
            moveIntoPlace(tmp, exec);
            store.markFlushed();
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Reads an existing exec; null (and a warning) if it is unreadable, so the caller replaces it. */
    private static ExecFileLoader loadOrNull(Path exec) {
        ExecFileLoader loader = new ExecFileLoader();
        try {
            loader.load(exec.toFile());
            return loader;
        } catch (IOException | RuntimeException e) {
            System.err.println("[pjacoco][WARN] existing " + exec.getFileName()
                    + " is not a readable exec (" + e + "); replacing it instead of merging");
            return null;
        }
    }

    /** Existing file's sessions + execution data, then this store's snapshot OR-merged on top. The
     *  existing sessions of the same testId collapse into one (earliest start, this stop), so repeated
     *  flushes do not pile up session entries. */
    private void writeMergedToStream(OutputStream os, ExecFileLoader loader, TestStore store,
                                     Map<Long, ClassProbes> snap, long stoppedAtMillis) throws Exception {
        ExecutionDataStore data = mergedData(loader, snap);
        SessionInfoStore sessions = new SessionInfoStore();
        long start = store.startedAtMillis();
        for (SessionInfo info : loader.getSessionInfoStore().getInfos()) {
            if (store.testId().equals(info.getId())) {
                start = Math.min(start, info.getStartTimeStamp());
            } else {
                sessions.visitSessionInfo(info);
            }
        }
        sessions.visitSessionInfo(new SessionInfo(store.testId(), start, stoppedAtMillis));
        ExecutionDataWriter w = new ExecutionDataWriter(os);
        sessions.accept(w);
        data.accept(w);
    }

    private static ExecutionDataStore mergedData(ExecFileLoader loader, Map<Long, ClassProbes> snap) {
        ExecutionDataStore data = loader.getExecutionDataStore();
        for (Map.Entry<Long, ClassProbes> e : snap.entrySet()) {
            ExecutionData mine = new ExecutionData(e.getKey(), e.getValue().className(), e.getValue().probes());
            try {
                data.visitClassExecution(mine);     // OR-merges probes of the same classId
            } catch (IllegalStateException incompatible) {
                // same classId but a different probe count/name (class redefined): keep the newer data
                ExecutionDataStore replaced = new ExecutionDataStore();
                for (ExecutionData d : data.getContents()) {
                    if (d.getId() != e.getKey()) replaced.put(d);
                }
                replaced.put(mine);
                data = replaced;
            }
        }
        return data;
    }

    private static void moveIntoPlace(Path tmp, Path target) throws Exception {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** {@code dir/<testId><ext>}, refusing a testId that is not a plain file name in {@code dir}
     *  (path separator, {@code ..}, absolute path): an externally supplied key must never write
     *  outside the output directory. */
    static Path target(Path dir, String testId, String ext) throws IOException {
        Path base = dir.toAbsolutePath().normalize();
        Path p = base.resolve(testId + ext).normalize();
        // The file must sit directly in base under exactly the requested name: a separator, "..", or an
        // absolute path changes the parent or the name (also for "a/../b", which normalizes back into base).
        if (!base.equals(p.getParent()) || !p.getFileName().toString().equals(testId + ext)) {
            throw new IOException("testId is not a plain file name, refusing to write: " + testId);
        }
        return p;
    }

    private static final AtomicLong TMP_SEQ = new AtomicLong();

    /** Creates an empty, uniquely named temp file next to the target. Unlike
     *  {@code Files.createTempFile} (always {@code rw-------} on POSIX) it follows the process umask,
     *  so the renamed file gets the same permissions a direct write would. */
    private static Path newTempFile(Path dir, String testId, String suffix) throws IOException {
        String prefix = "." + safePrefix(testId) + "." + Long.toHexString(System.nanoTime()) + "-";
        for (int attempt = 0; ; attempt++) {
            Path tmp = dir.resolve(prefix + TMP_SEQ.incrementAndGet() + suffix);
            try {
                Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close();
                return tmp;
            } catch (FileAlreadyExistsException e) {
                if (attempt >= 100) throw e;
            }
        }
    }

    /** Temp-file prefix: no path separators, bounded length. */
    private static String safePrefix(String testId) {
        String p = testId.replace('/', '_').replace('\\', '_');
        if (p.length() > 40) p = p.substring(0, 40);
        while (p.length() < 3) p = p + "_";
        return p;
    }

    /** Write .json sidecar only (Priority 3 may call this separately). For a continued store
     *  (generation &gt; 0) {@code classCount} and {@code recordedProbes} describe the merged exec on disk,
     *  so they match what a report of that exec shows; the drop ratio still uses this generation's own
     *  probes, which is what its {@code droppedProbes} counts against. */
    public void writeSidecarFile(Path dir, TestStore store, String result, String commitSha,
                                 long stoppedAtMillis, String status) throws Exception {
        Files.createDirectories(dir);
        Path sidecar = target(dir, store.testId(), ".json");
        Map<Long, ClassProbes> snap = store.snapshot();
        long recordedProbes = countRecordedProbes(snap);
        long classCount = store.classCount();
        long fileRecordedProbes = recordedProbes;
        if (store.generation() > 0) {
            Path exec = target(dir, store.testId(), ".exec");
            ExecFileLoader onDisk = Files.isRegularFile(exec) ? loadOrNull(exec) : null;
            if (onDisk != null) {
                classCount = onDisk.getExecutionDataStore().getContents().size();
                fileRecordedProbes = countRecordedProbes(onDisk.getExecutionDataStore());
            }
        }
        String json = buildSidecarJson(store, result, stoppedAtMillis, status, recordedProbes,
                classCount, fileRecordedProbes).toString();
        Path tmp = newTempFile(sidecar.getParent(), store.testId(), ".json.tmp");
        try {
            Files.write(tmp, json.getBytes("UTF-8"));
            moveIntoPlace(tmp, sidecar);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** @param status "complete" for a normal stop, "partial" for a shutdown-forced dump. */
    public void write(Path dir, TestStore store, String result, String commitSha,
                      long stoppedAtMillis, String status) throws Exception {
        writeExecFile(dir, store, stoppedAtMillis);
        writeSidecarFile(dir, store, result, commitSha, stoppedAtMillis, status);
    }

    /** Convenience overload used by a normal stop. */
    public void write(Path dir, TestStore store, String result, String commitSha,
                      long stoppedAtMillis) throws Exception {
        write(dir, store, result, commitSha, stoppedAtMillis, "complete");
    }

    public long countRecordedProbes(TestStore store) {
        return countRecordedProbes(store.snapshot());
    }

    private long writeExecToStream(OutputStream os, TestStore store, Map<Long, ClassProbes> snap,
                                   long stoppedAtMillis) throws Exception {
        ExecutionDataWriter w = new ExecutionDataWriter(os);
        w.visitSessionInfo(new SessionInfo(store.testId(), store.startedAtMillis(), stoppedAtMillis));
        long recordedProbes = 0;
        for (Map.Entry<Long, ClassProbes> e : snap.entrySet()) {
            boolean[] probes = e.getValue().probes();
            for (boolean hit : probes) {
                if (hit) {
                    recordedProbes++;
                }
            }
            w.visitClassExecution(new ExecutionData(e.getKey(), e.getValue().className(), probes));
        }
        return recordedProbes;
    }

    private Json buildSidecarJson(TestStore store, String result, long stoppedAtMillis, String status,
                                  long recordedProbes, long classCount, long fileRecordedProbes) {
        Json j = new Json()
                .put("testId", store.testId())
                .put("exec", store.testId() + ".exec")
                .put("precision", "line")
                .put("startedAtMillis", store.startedAtMillis())
                .put("stoppedAtMillis", stoppedAtMillis)
                .put("durationMs", stoppedAtMillis - store.startedAtMillis())
                .put("result", result)
                .put("classCount", classCount)
                .put("retryCount", store.retryCount())
                .put("shardId", store.shardId())
                .put("status", status)
                // issue #4: enough to place a trace exec on the test timeline after the fact
                .put("flushCount", store.flushCount())
                .put("generation", store.generation())
                .put("keySource", store.keySource());
        if (store.firstProbeAtMillis() > 0L) j.put("firstProbeAtMillis", store.firstProbeAtMillis());
        if (store.lastProbeAtMillis() > 0L) j.put("lastProbeAtMillis", store.lastProbeAtMillis());
        long dropped = store.droppedProbes();
        if (dropped > 0) {
            long denom = dropped + recordedProbes;
            double ratio = denom == 0 ? 0.0 : (double) dropped / (double) denom;
            j.put("droppedProbes", dropped)
             .put("recordedProbes", fileRecordedProbes);
            if (ratio > incompleteAttributionThreshold) {
                j.put("incompleteAttribution", true)
                 .put("attribution", "exact");
            }
        }
        return j;
    }

    private static long countRecordedProbes(ExecutionDataStore data) {
        long recordedProbes = 0;
        for (ExecutionData d : data.getContents()) {
            for (boolean hit : d.getProbes()) {
                if (hit) recordedProbes++;
            }
        }
        return recordedProbes;
    }

    private static long countRecordedProbes(Map<Long, ClassProbes> snap) {
        long recordedProbes = 0;
        for (Map.Entry<Long, ClassProbes> e : snap.entrySet()) {
            for (boolean hit : e.getValue().probes()) {
                if (hit) {
                    recordedProbes++;
                }
            }
        }
        return recordedProbes;
    }
}
