package io.pjacoco.agent.inbound.messaging;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.store.TestKeys;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.bytebuddy.asm.Advice;

/**
 * Woven into message-listener {@code onMessage(..)} methods (issue #5): when the consumed message
 * carries the {@code testKeyHeader}, its value is the testId for the duration of the listener call.
 *
 * <p>Like the servlet advice, the message is read by reflection through the public API types, so the
 * agent has no compile or runtime dependency on any messaging library. Supported message shapes:
 * <ul>
 *   <li>Kafka {@code ConsumerRecord} — {@code headers().lastHeader(name).value()} as UTF-8;</li>
 *   <li>JMS {@code Message} (javax / jakarta) — {@code getStringProperty(name)};</li>
 *   <li>Spring AMQP {@code Message} — {@code getMessageProperties().getHeader(name)};</li>
 *   <li>Spring messaging {@code Message<?>} — {@code getHeaders().get(name)}.</li>
 * </ul>
 * The context is pinned (a tracer scope opened inside the listener cannot replace it) and the
 * previous context of the consumer thread is restored on exit, so nested listener adapters and
 * pooled consumer threads keep their own state. A header value the registry refuses (strict mode) or
 * that is not a plain file name blocks attribution for the call instead of leaving the consumer
 * thread's tracer context in place.
 *
 * <p>Reflective method lookups are cached per class ({@link ClassValue}), so a message type is
 * introspected once, not on every message.
 */
public final class MessagingAdvice {
    /** Bound once by MessagingInboundActivator. */
    public static volatile TestStoreRegistry registry;
    /** Header (Kafka header / JMS property / AMQP header) holding the testId; null = off. */
    public static volatile String testKeyHeader;
    /** Bound once by MessagingInboundActivator; null in tests that need no metrics. */
    public static volatile Metrics metrics;

    private MessagingAdvice() {}

    /**
     * Activates the store named by the message's test key header.
     * @return the state to restore on exit, or {@code null} when nothing was changed.
     */
    public static Object[] activate(Object message) {
        try {
            TestStoreRegistry reg = registry;
            String name = testKeyHeader;
            if (reg == null || name == null || message == null) return null;
            String value = readHeader(message, name);
            if (value == null) return null;               // no header: keep the consumer thread's context
            TestStore store = null;
            if (TestKeys.isSafeExternalKey(value)) {
                store = reg.active(value, "header");      // plain registry contract (REQ-MM-006)
            } else {
                Metrics m = metrics;
                if (m != null) m.unsafeTestKeys.incrementAndGet();
            }
            Object[] previous = new Object[] {CoverageContext.get(), Boolean.valueOf(CoverageContext.isPinned())};
            if (store != null) {
                CoverageContext.setPinned(store);
            } else {
                // The message named a test the registry refused: block attribution for this call so the
                // consumer thread's tracer context cannot collect it into a trace exec. Restored on exit.
                CoverageContext.setBlocked();
            }
            return previous;
        } catch (Throwable ignored) {
            return null;   // never disturb the app
        }
    }

    public static void deactivate(Object[] previous) {
        if (previous == null) return;
        try {
            CoverageContext.restore((TestStore) previous[0], ((Boolean) previous[1]).booleanValue());
        } catch (Throwable ignored) { }
    }

    /** Reads {@code name} from any supported message type; null when absent or unsupported. */
    public static String readHeader(Object message, String name) {
        if (message == null || name == null) return null;
        // Kafka ConsumerRecord
        Object headers = invoke(message, "headers");
        if (headers != null) {
            Object header = invoke(headers, "lastHeader", name);
            if (header != null) return text(invoke(header, "value"));
            if (!(headers instanceof Map)) return null;
        }
        // JMS Message
        Method jms = find(message.getClass(), "getStringProperty", String.class);
        if (jms != null) return text(call(jms, message, name));
        // Spring AMQP Message
        Object props = invoke(message, "getMessageProperties");
        if (props != null) return text(invoke(props, "getHeader", name));
        // Spring messaging Message<?> (MessageHeaders is a Map)
        Object springHeaders = invoke(message, "getHeaders");
        if (springHeaders instanceof Map) return text(((Map<?, ?>) springHeaders).get(name));
        return null;
    }

    private static String text(Object v) {
        String s;
        if (v == null) return null;
        if (v instanceof byte[]) s = new String((byte[]) v, StandardCharsets.UTF_8);
        else s = v.toString();
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    private static Object invoke(Object target, String method) {
        Method m = find(target.getClass(), method);
        return m == null ? null : call(m, target);
    }

    private static Object invoke(Object target, String method, String arg) {
        Method m = find(target.getClass(), method, String.class);
        return m == null ? null : call(m, target, arg);
    }

    private static Object call(Method m, Object target, Object... args) {
        try {
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Finds a public method declared by a public type in {@code type}'s hierarchy (class or interface),
     * so the call works even when the runtime class itself is not public.
     */
    static Method find(Class<?> type, String name, Class<?>... params) {
        ConcurrentHashMap<String, Object> perClass = LOOKUPS.get(type);
        String key = signature(name, params);
        Object cached = perClass.get(key);
        if (cached == null) {
            Method found = lookup(type, name, params);
            cached = found == null ? MISSING : found;
            perClass.putIfAbsent(key, cached);
        }
        return cached == MISSING ? null : (Method) cached;
    }

    /** Cache marker for "no such public method". */
    private static final Object MISSING = new Object();

    /** Per-class lookup results, keyed by method signature. Stored on the Class itself (no leak). */
    private static final ClassValue<ConcurrentHashMap<String, Object>> LOOKUPS =
            new ClassValue<ConcurrentHashMap<String, Object>>() {
                @Override
                protected ConcurrentHashMap<String, Object> computeValue(Class<?> type) {
                    return new ConcurrentHashMap<String, Object>(4);
                }
            };

    private static String signature(String name, Class<?>... params) {
        if (params.length == 0) return name;
        StringBuilder b = new StringBuilder(name).append('(');
        for (Class<?> p : params) b.append(p.getName()).append(',');
        return b.toString();
    }

    private static Method lookup(Class<?> type, String name, Class<?>... params) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            Method m = declared(c, name, params);
            if (m != null) return m;
            Method fromInterface = fromInterfaces(c, name, params);
            if (fromInterface != null) return fromInterface;
        }
        return null;
    }

    private static Method fromInterfaces(Class<?> c, String name, Class<?>... params) {
        for (Class<?> i : c.getInterfaces()) {
            Method m = declared(i, name, params);
            if (m != null) return m;
            m = fromInterfaces(i, name, params);
            if (m != null) return m;
        }
        return null;
    }

    private static Method declared(Class<?> c, String name, Class<?>... params) {
        if (!Modifier.isPublic(c.getModifiers())) return null;
        try {
            Method m = c.getDeclaredMethod(name, params);
            return Modifier.isPublic(m.getModifiers()) ? m : null;
        } catch (Throwable t) {
            return null;
        }
    }

    @Advice.OnMethodEnter(suppress = Throwable.class)
    static Object[] enter(@Advice.Argument(0) Object message) { return activate(message); }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    static void exit(@Advice.Enter Object[] previous) { deactivate(previous); }
}
