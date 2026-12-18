package sample.messaging;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.store.TestStore;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/** Listener fixtures written the way an application writes them (issue #5 weave IT). */
public final class MessagingListeners {
    public static final AtomicReference<String> SEEN = new AtomicReference<String>();

    private MessagingListeners() {}

    static void capture() {
        TestStore s = CoverageContext.get();
        SEEN.set(s == null ? null : s.testId());
    }

    public static final class JmsListener implements javax.jms.MessageListener {
        @Override public void onMessage(javax.jms.Message message) { capture(); }
    }

    public static final class KafkaListener implements org.springframework.kafka.listener.MessageListener<String, String> {
        @Override public void onMessage(ConsumerRecord<String, String> data) { capture(); }
    }

    public static final class AmqpListener implements org.springframework.amqp.core.MessageListener {
        @Override public void onMessage(org.springframework.amqp.core.Message message) { capture(); }
    }

    // --- two- and three-argument listener shapes (review of PR #6) ---

    public static final class SessionAwareJmsListener
            implements org.springframework.jms.listener.SessionAwareMessageListener<javax.jms.Message> {
        @Override public void onMessage(javax.jms.Message message, javax.jms.Session session) { capture(); }
    }

    public static final class ChannelAwareAmqpListener
            implements org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener {
        @Override public void onMessage(org.springframework.amqp.core.Message message,
                                        com.rabbitmq.client.Channel channel) { capture(); }
    }

    public static final class AckConsumerKafkaListener
            implements org.springframework.kafka.listener.AcknowledgingConsumerAwareMessageListener<String, String> {
        @Override public void onMessage(ConsumerRecord<String, String> data,
                                        org.springframework.kafka.support.Acknowledgment ack,
                                        org.apache.kafka.clients.consumer.Consumer<?, ?> consumer) { capture(); }
    }
}
