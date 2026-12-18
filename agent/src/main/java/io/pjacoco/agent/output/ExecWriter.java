package io.pjacoco.agent.output;

import io.pjacoco.agent.store.ClassProbes;
import io.pjacoco.agent.store.TestStore;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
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
     *  renamed over the target, so a reader never sees a half-written exec.
     *
     *  <p>A store that continues an earlier, already-flushed store of the same key
     *  ({@link TestStore#generation()} &gt; 0: the reaper or the cap evicted it and a later probe recreated
     *  it) is OR-merged into the existing file instead of replacing it, so the coverage the predecessor
     *  wrote is kept (issue #1). Generation 0 keeps the overwrite semantics (a fresh store's snapshot is
     *  cumulative; a control-plane re-start is a retry that replaces the previous attempt). */
    public void writeExecFile(Path dir, TestStore store, long stoppedAtMillis) throws Exception {
        Files.createDirectories(dir);
        store.observeActivity(stoppedAtMillis);
        Path exec = dir.resolve(store.testId() + ".exec");
        Map<Long, ClassProbes> snap = store.snapshot();
        Path tmp = Files.createTempFile(dir, "." + safePrefix(store.testId()), ".exec.tmp");
        try {
            OutputStream os = new BufferedOutputStream(Files.newOutputStream(tmp));
            try {
                if (store.generation() > 0 && Files.isRegularFile(exec)) {
                    writeMergedToStream(os, exec, store, snap, stoppedAtMillis);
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

    /** Existing file's sessions + execution data, then this store's snapshot OR-merged on top. */
    private void writeMergedToStream(OutputStream os, Path existing, TestStore store,
                                     Map<Long, ClassProbes> snap, long stoppedAtMillis) throws Exception {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(existing.toFile());
        ExecutionDataStore data = loader.getExecutionDataStore();
        SessionInfoStore sessions = loader.getSessionInfoStore();
        sessions.visitSessionInfo(new SessionInfo(store.testId(), store.startedAtMillis(), stoppedAtMillis));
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
        ExecutionDataWriter w = new ExecutionDataWriter(os);
        sessions.accept(w);
        data.accept(w);
    }

    private static void moveIntoPlace(Path tmp, Path target) throws Exception {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Temp-file prefix: createTempFile needs at least 3 chars and no path separators. */
    private static String safePrefix(String testId) {
        String p = testId.replace('/', '_').replace('\\', '_');
        if (p.length() > 40) p = p.substring(0, 40);
        while (p.length() < 3) p = p + "_";
        return p;
    }

    /** Write .json sidecar only (Priority 3 may call this separately). */
    public void writeSidecarFile(Path dir, TestStore store, String result, String commitSha,
                                 long stoppedAtMillis, String status) throws Exception {
        Files.createDirectories(dir);
        Map<Long, ClassProbes> snap = store.snapshot();
        long recordedProbes = countRecordedProbes(snap);
        String json = buildSidecarJson(store, result, stoppedAtMillis, status, recordedProbes).toString();
        Path sidecar = dir.resolve(store.testId() + ".json");
        Path tmp = Files.createTempFile(dir, "." + safePrefix(store.testId()), ".json.tmp");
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
                                  long recordedProbes) {
        Json j = new Json()
                .put("testId", store.testId())
                .put("exec", store.testId() + ".exec")
                .put("precision", "line")
                .put("startedAtMillis", store.startedAtMillis())
                .put("stoppedAtMillis", stoppedAtMillis)
                .put("durationMs", stoppedAtMillis - store.startedAtMillis())
                .put("result", result)
                .put("classCount", store.classCount())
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
             .put("recordedProbes", recordedProbes);
            if (ratio > incompleteAttributionThreshold) {
                j.put("incompleteAttribution", true)
                 .put("attribution", "exact");
            }
        }
        return j;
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
