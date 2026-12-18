package io.pjacoco.agent.inbound.messaging;

import static net.bytebuddy.matcher.ElementMatchers.declaresMethod;
import static net.bytebuddy.matcher.ElementMatchers.failSafe;
import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.pjacoco.agent.inbound.InboundActivator;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Weaves {@link MessagingAdvice} into message listeners so a test key carried in a message header
 * selects the test store on the consumer thread (issue #5). Installed only when {@code testKeyHeader}
 * is set.
 *
 * <p>Woven listener types (each only if present on the target app's classpath):
 * <ul>
 *   <li>{@code javax.jms.MessageListener} / {@code jakarta.jms.MessageListener} — {@code onMessage(Message)};</li>
 *   <li>Spring JMS {@code SessionAwareMessageListener} — {@code onMessage(Message, Session)};</li>
 *   <li>Spring Kafka {@code GenericMessageListener} family — {@code onMessage(ConsumerRecord, ..)}
 *       (record listeners; batch listeners are not woven);</li>
 *   <li>Spring AMQP {@code MessageListener} / {@code ChannelAwareMessageListener} — {@code onMessage(Message[, Channel])}.</li>
 * </ul>
 */
public final class MessagingInboundActivator implements InboundActivator {

    static final String[] LISTENER_TYPES = {
            "javax.jms.MessageListener",
            "jakarta.jms.MessageListener",
            "org.springframework.jms.listener.SessionAwareMessageListener",
            "org.springframework.kafka.listener.GenericMessageListener",
            "org.springframework.amqp.core.MessageListener",
            "org.springframework.amqp.rabbit.api.ChannelAwareMessageListener",
            "org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener",
    };

    static final String[] MESSAGE_TYPES = {
            "javax.jms.Message",
            "jakarta.jms.Message",
            "org.apache.kafka.clients.consumer.ConsumerRecord",
            "org.springframework.amqp.core.Message",
    };

    private final AgentLog log;

    public MessagingInboundActivator(TestStoreRegistry registry, Metrics metrics, AgentLog log,
                                     String testKeyHeader) {
        this.log = log;
        MessagingAdvice.registry = registry;
        MessagingAdvice.metrics = metrics;
        MessagingAdvice.testKeyHeader = (testKeyHeader == null || testKeyHeader.trim().isEmpty())
                ? null : testKeyHeader.trim();
    }

    static ElementMatcher.Junction<TypeDescription> listenerTypes() {
        ElementMatcher.Junction<TypeDescription> superTypes = named(LISTENER_TYPES[0]);
        for (int i = 1; i < LISTENER_TYPES.length; i++) superTypes = superTypes.or(named(LISTENER_TYPES[i]));
        // Cheap name/shape checks first; the super-type walk (which may resolve classes) runs last and
        // is fail-safe, so an unresolvable hierarchy is simply not matched.
        return not(isInterface())
                .and(not(isSynthetic()))
                .and(not(nameStartsWith("java.")))
                .and(not(nameStartsWith("jdk.")))
                .and(not(nameStartsWith("sun.")))
                .and(not(nameStartsWith("com.sun.")))
                .and(not(nameStartsWith("io.pjacoco.")))
                .and(not(nameStartsWith("net.bytebuddy.")))
                .and(not(nameStartsWith("org.jacoco.")))
                .and(not(nameStartsWith("org.objectweb.asm.")))
                .and(declaresMethod(named("onMessage")))
                .and(failSafe(hasSuperType(superTypes)));
    }

    static ElementMatcher.Junction<MethodDescription> onMessageMethods() {
        ElementMatcher.Junction<TypeDescription> messages = named(MESSAGE_TYPES[0]);
        for (int i = 1; i < MESSAGE_TYPES.length; i++) messages = messages.or(named(MESSAGE_TYPES[i]));
        return named("onMessage")
                .and(not(isAbstract()))
                .and(not(isBridge()))
                .and(takesArguments(1).or(takesArguments(2)).or(takesArguments(3)))
                .and(takesArgument(0, messages));
    }

    /** Never fails the agent start-up (REQ-003): messaging attribution is optional, the app is not. */
    @Override
    public void install(Instrumentation inst) {
        try {
            new AgentBuilder.Default()
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .type(listenerTypes())
                    .transform((builder, type, classLoader, module, pd) -> builder.visit(
                            Advice.to(MessagingAdvice.class).on(onMessageMethods())))
                    .installOn(inst);
        } catch (Throwable t) {
            String msg = "messaging listener weave not installed; testKeyHeader works for HTTP only: " + t;
            if (log != null) log.warn("messaging-weave", msg);
            else System.err.println("[pjacoco][WARN] " + msg);
        }
    }
}
