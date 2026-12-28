package io.github.notificationengine.service;

import io.github.notificationengine.config.EngineProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polling trigger for {@link NotificationProcessor}. Polling a database queue keeps the engine
 * broker-free and horizontally scalable: multiple app instances can run this scheduler safely
 * because claims use atomic lease updates.
 */
@Component
@ConditionalOnProperty(prefix = "notifications.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
public class WorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerScheduler.class);
    private static final int MAX_DRAIN_ROUNDS_PER_TICK = 10;

    private final NotificationProcessor processor;
    private final EngineProperties properties;

    public WorkerScheduler(NotificationProcessor processor, EngineProperties properties) {
        this.processor = processor;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${notifications.worker.poll-interval-ms:500}")
    public void poll() {
        try {
            int rounds = 0;
            int claimed;
            do {
                claimed = processor.processDue();
                rounds++;
            } while (claimed >= properties.worker().batchSize() && rounds < MAX_DRAIN_ROUNDS_PER_TICK);
        } catch (RuntimeException ex) {
            log.error("Notification worker poll failed", ex);
        }
    }
}
