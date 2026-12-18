package io.pjacoco.agent.inbound.messaging;

import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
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

    public MessagingInboundActivator(TestStoreRegistry registry, Metrics metrics, AgentLog log,
                                     String testKeyHeader) {
        MessagingAdvice.registry = registry;
        MessagingAdvice.testKeyHeader = (testKeyHeader == null || testKeyHeader.trim().isEmpty())
                ? null : testKeyHeader.trim();
    }

    static ElementMatcher.Junction<TypeDescription> listenerTypes() {
        ElementMatcher.Junction<TypeDescription> superTypes = named(LISTENER_TYPES[0]);
        for (int i = 1; i < LISTENER_TYPES.length; i++) superTypes = superTypes.or(named(LISTENER_TYPES[i]));
        return not(isInterface())
                .and(not(nameStartsWith("java.")))
                .and(not(nameStartsWith("jdk.")))
                .and(not(nameStartsWith("sun.")))
                .and(not(nameStartsWith("io.pjacoco.")))
                .and(not(nameStartsWith("net.bytebuddy.")))
                .and(hasSuperType(superTypes));
    }

    static ElementMatcher.Junction<MethodDescription> onMessageMethods() {
        ElementMatcher.Junction<TypeDescription> messages = named(MESSAGE_TYPES[0]);
        for (int i = 1; i < MESSAGE_TYPES.length; i++) messages = messages.or(named(MESSAGE_TYPES[i]));
        return named("onMessage")
                .and(not(isAbstract()))
                .and(takesArguments(1).or(takesArguments(2)).or(takesArguments(3)))
                .and(takesArgument(0, messages));
    }

    @Override
    public void install(Instrumentation inst) {
        new AgentBuilder.Default()
                .disableClassFormatChanges()
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .type(listenerTypes())
                .transform((builder, type, classLoader, module, pd) -> builder.visit(
                        Advice.to(MessagingAdvice.class).on(onMessageMethods())))
                .installOn(inst);
    }
}
