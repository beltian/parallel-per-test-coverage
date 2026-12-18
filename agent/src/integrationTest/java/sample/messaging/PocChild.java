package sample.messaging;

import io.pjacoco.agent.api.CoverageControl;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * Child JVM for {@code PocAttributionForkedE2E}: runs under the real {@code -javaagent} and exercises
 * the issue #2 and #5 paths end to end. Each phase runs code in its own class so the parent can tell
 * from the exec files where every phase's coverage went.
 */
public final class PocChild {
    public static final class StartupWork { public static int run() { return 1; } }
    public static final class ConsumeWork { public static int run() { return 2; } }
    public static final class OrphanWork { public static int run() { return 3; } }
    public static final class BetweenWork { public static int run() { return 4; } }

    /** A Spring Kafka record listener as an application writes it. */
    public static final class OrderListener implements org.springframework.kafka.listener.MessageListener<String, String> {
        @Override public void onMessage(ConsumerRecord<String, String> data) { ConsumeWork.run(); }
    }

    private PocChild() {}

    private static void onNewThread(Runnable r) throws InterruptedException {
        Thread t = new Thread(r);
        t.start();
        t.join();
    }

    public static void main(String[] args) throws Exception {
        StartupWork.run();                                       // before any test: _startup
        CoverageControl.activate("KafkaIT#order", null);
        onNewThread(() -> {                                      // consumer thread, header carries the test
            ConsumerRecord<String, String> rec = new ConsumerRecord<String, String>("orders", 0, 0L, "k", "v");
            rec.headers().add("X-Test-Id", "KafkaIT#order".getBytes(StandardCharsets.UTF_8));
            new OrderListener().onMessage(rec);
        });
        onNewThread(OrphanWork::run);                            // no context, one test active: _single-active
        CoverageControl.deactivate("KafkaIT#order", "passed");
        BetweenWork.run();                                       // after the test: _unattributed
        System.out.println("CHILD_DONE");
    }
}
