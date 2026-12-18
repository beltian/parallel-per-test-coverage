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
}
