package io.pjacoco.agent.store;

/**
 * Validation for test keys that arrive from outside the test harness — the {@code testKeyHeader} of an
 * HTTP request or a message, and the {@code test.id} baggage headers. Such a key becomes a file name
 * ({@code <key>.exec}, {@code <key>.json}) in the output directory, so it must be a plain file name:
 * no path separator, no {@code ..}, no control character, and at most {@value #MAX_LENGTH} UTF-8
 * bytes so that it fits a file system's file-name limit.
 *
 * <p>{@link io.pjacoco.agent.output.ExecWriter} independently refuses any key whose file would land
 * outside the output directory, so this check is the first of two layers.
 */
public final class TestKeys {
    /** UTF-8 bytes: the 255-byte file-name limit minus the longest suffix ({@code .exec}/{@code .json}).
     *  Counted in bytes, not chars, because a Korean or CJK char takes three bytes on disk. */
    static final int MAX_LENGTH = 200;

    private TestKeys() {}

    /** True if {@code key} is usable as a file-name stem in the output directory. */
    public static boolean isSafeExternalKey(String key) {
        if (key == null || key.isEmpty()) return false;
        if (key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_LENGTH) return false;
        if (key.contains("..")) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }
}
