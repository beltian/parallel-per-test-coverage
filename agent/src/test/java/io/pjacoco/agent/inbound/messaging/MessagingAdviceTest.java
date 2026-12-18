package io.pjacoco.agent.inbound.messaging;

import static org.junit.jupiter.api.Assertions.*;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Issue #5 (consumer side): the test key travels in a message header. Shapes mirror the real APIs. */
public class MessagingAdviceTest {

    // --- Kafka-shaped: ConsumerRecord.headers().lastHeader(name).value() ---
    public interface Header { byte[] value(); }
    public interface Headers { Header lastHeader(String key); }
    public static final class Record {
        private final Map<String, byte[]> h = new HashMap<String, byte[]>();
        Record with(String k, String v) { h.put(k, v.getBytes(StandardCharsets.UTF_8)); return this; }
        public Headers headers() {
            return key -> h.containsKey(key) ? (Header) () -> h.get(key) : null;
        }
    }
    // --- JMS-shaped: Message.getStringProperty(name) ---
    public static final class JmsMessage {
        private final String v;
        JmsMessage(String v) { this.v = v; }
        public String getStringProperty(String name) { return "X-Test-Id".equals(name) ? v : null; }
    }
    // --- Spring AMQP-shaped: getMessageProperties().getHeader(name) ---
    public static final class AmqpProps {
        public <T> T getHeader(String name) {
            @SuppressWarnings("unchecked") T t = (T) ("X-Test-Id".equals(name) ? "AmqpIT#t" : null);
            return t;
        }
    }
    public static final class AmqpMessage {
        public AmqpProps getMessageProperties() { return new AmqpProps(); }
    }

    @AfterEach
    void reset() {
        MessagingAdvice.registry = null;
        MessagingAdvice.testKeyHeader = null;
        CoverageContext.clear();
    }

    @Test
    void readsEachMessageShape() {
        assertEquals("KafkaIT#t", MessagingAdvice.readHeader(new Record().with("X-Test-Id", "KafkaIT#t"), "X-Test-Id"));
        assertNull(MessagingAdvice.readHeader(new Record(), "X-Test-Id"));
        assertEquals("JmsIT#t", MessagingAdvice.readHeader(new JmsMessage(" JmsIT#t "), "X-Test-Id"));
        assertNull(MessagingAdvice.readHeader(new JmsMessage(""), "X-Test-Id"));
        assertEquals("AmqpIT#t", MessagingAdvice.readHeader(new AmqpMessage(), "X-Test-Id"));
        assertNull(MessagingAdvice.readHeader("not a message", "X-Test-Id"));
    }

    @Test
    void activatePinsAndExitRestoresThePreviousContext(@TempDir Path dir) {
        TestStoreRegistry r = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 100, () -> 0L, true);
        r.start("KafkaIT#t", null, null);
        MessagingAdvice.registry = r;
        MessagingAdvice.testKeyHeader = "X-Test-Id";
        TestStore before = r.forCoverageKey("some-trace");
        CoverageContext.set(before);

        Object[] saved = MessagingAdvice.activate(new Record().with("X-Test-Id", "KafkaIT#t"));
        assertNotNull(saved);
        assertEquals("KafkaIT#t", CoverageContext.get().testId());
        assertTrue(CoverageContext.isPinned());
        assertEquals("control,header", r.peek("KafkaIT#t").keySource());

        MessagingAdvice.deactivate(saved);
        assertSame(before, CoverageContext.get(), "consumer thread gets its own context back");
        assertFalse(CoverageContext.isPinned());
    }

    @Test
    void noHeaderOrOptionOffChangesNothing(@TempDir Path dir) {
        TestStoreRegistry r = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 100, () -> 0L, true);
        MessagingAdvice.registry = r;
        assertNull(MessagingAdvice.activate(new Record().with("X-Test-Id", "x")), "option off");
        MessagingAdvice.testKeyHeader = "X-Test-Id";
        assertNull(MessagingAdvice.activate(new Record()), "no header");
        assertNull(CoverageContext.get());
        MessagingAdvice.deactivate(null);
    }

    @Test
    void refusedHeaderKeyBlocksTheConsumerTracerContextAndRestoresIt(@TempDir Path dir) {
        // Review of PR #6: strict registry, the consumer thread already sits in a tracer (trace) store,
        // and the message names a test that was never started. Its coverage must not go to the trace.
        TestStoreRegistry r = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 100, () -> 0L, true);
        MessagingAdvice.registry = r;
        MessagingAdvice.testKeyHeader = "X-Test-Id";
        TestStore trace = r.forCoverageKey("consumer-trace");
        CoverageContext.set(trace);

        Object[] saved = MessagingAdvice.activate(new Record().with("X-Test-Id", "NotStarted"));
        assertNotNull(saved, "a refused key still changes the context, so exit must restore it");
        assertNull(CoverageContext.get(), "not the consumer's trace store");
        assertTrue(CoverageContext.isPinned(), "blocked against tracer scopes");
        assertNull(r.peek("NotStarted"));

        MessagingAdvice.deactivate(saved);
        assertSame(trace, CoverageContext.get());
        assertFalse(CoverageContext.isPinned());
    }

    @Test
    void pathLikeHeaderKeyIsRefusedAndCounted(@TempDir Path dir) {
        TestStoreRegistry r = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                /*lenient*/ true, 100, () -> 0L, false);
        Metrics m = new Metrics();
        MessagingAdvice.registry = r;
        MessagingAdvice.metrics = m;
        MessagingAdvice.testKeyHeader = "X-Test-Id";
        try {
            Object[] saved = MessagingAdvice.activate(new Record().with("X-Test-Id", "../../tmp/evil"));
            assertNull(CoverageContext.get());
            assertNull(r.peek("../../tmp/evil"), "lenient mode does not create it either");
            assertEquals(1, m.unsafeTestKeys.get());
            MessagingAdvice.deactivate(saved);
        } finally {
            MessagingAdvice.metrics = null;
        }
    }

    @Test
    void methodLookupsAreCachedPerClass() {
        java.lang.reflect.Method first = MessagingAdvice.find(JmsMessage.class, "getStringProperty", String.class);
        assertNotNull(first);
        assertSame(first, MessagingAdvice.find(JmsMessage.class, "getStringProperty", String.class),
                "second lookup is served from the cache");
        assertNull(MessagingAdvice.find(JmsMessage.class, "noSuchMethod"));
        assertNull(MessagingAdvice.find(JmsMessage.class, "noSuchMethod"), "misses are cached too");
    }
}
