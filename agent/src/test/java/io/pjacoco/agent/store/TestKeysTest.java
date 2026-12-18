package io.pjacoco.agent.store;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Review of PR #6: externally supplied test keys must be plain file names. */
class TestKeysTest {
    @Test
    void ordinaryTestIdsAreAccepted() {
        for (String ok : new String[] {"OrderIT#create", "KafkaIT#order", "4bf92f3577b34da6a3ce929d0e0e4736",
                "com.acme.FooTest#bar[1] x=2", "a.b", "_x"}) {
            assertTrue(TestKeys.isSafeExternalKey(ok), ok);
        }
    }

    @Test
    void pathLikeOrControlKeysAreRefused() {
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i <= TestKeys.MAX_LENGTH; i++) tooLong.append('a');
        for (String bad : new String[] {null, "", "..", "../x", "a/b", "a\\b", "/etc/passwd", "a..b",
                "x\u0000y", "x\ny", "x\u007fy", tooLong.toString()}) {
            assertFalse(TestKeys.isSafeExternalKey(bad), String.valueOf(bad));
        }
    }

    /** Re-review of PR #6: the limit is UTF-8 bytes, since a Hangul char is one Java char but three bytes. */
    @Test
    void lengthLimitCountsUtf8Bytes() {
        StringBuilder hangul = new StringBuilder();
        for (int i = 0; i < TestKeys.MAX_LENGTH / 3; i++) hangul.append('\uD14C');      // 66 x "테" = 198 bytes
        assertTrue(TestKeys.isSafeExternalKey(hangul.toString()), "198 bytes fits");
        assertTrue(TestKeys.isSafeExternalKey(hangul + "ab"), "200 bytes fits");
        assertFalse(TestKeys.isSafeExternalKey(hangul + "abc"), "201 bytes does not");
        assertFalse(TestKeys.isSafeExternalKey(hangul + "\uD14C"), "201 bytes in 67 chars does not");

        StringBuilder cjk90 = new StringBuilder();
        for (int i = 0; i < 90; i++) cjk90.append('\u4E2D');                            // 90 chars, 270 bytes
        assertFalse(TestKeys.isSafeExternalKey(cjk90.toString()), "well under 200 chars but over 255 bytes");
    }
}
