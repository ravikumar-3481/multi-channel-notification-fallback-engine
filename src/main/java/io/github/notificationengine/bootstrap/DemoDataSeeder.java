package io.github.notificationengine.bootstrap;

import io.github.notificationengine.config.EngineProperties;
import io.github.notificationengine.domain.Recipient;
import io.github.notificationengine.repository.RecipientRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;

/**
 * Seeds a few recipients for local demos and curl examples. Disable with
 * {@code notifications.demo-data.enabled=false}.
 */
@Component
@Order(20)
public class DemoDataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    private final RecipientRepository recipientRepository;
    private final EngineProperties properties;
    private final Clock clock;

    public DemoDataSeeder(RecipientRepository recipientRepository, EngineProperties properties, Clock clock) {
        this.recipientRepository = recipientRepository;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!properties.demoData().enabled()) {
            return;
        }
        Instant now = clock.instant();
        List<Recipient> demoRecipients = List.of(
                new Recipient("demo-user", "Asha Verma", "asha@example.com", false,
                        "+919876543210", false, "device-token-asha", false,
                        "Asia/Kolkata", "en-IN", LocalTime.of(22, 0), LocalTime.of(8, 0), now, now),
                new Recipient("demo-email-only", "Rahul Mehta", "rahul@example.com", false,
                        null, false, null, false,
                        "Asia/Kolkata", "en-IN", LocalTime.of(23, 0), LocalTime.of(7, 0), now, now),
                new Recipient("demo-unreachable", "Sam Rao", null, true,
                        null, true, null, true,
                        "UTC", "en", null, null, now, now),
                new Recipient("demo-fallback", "Neha Shah", "neha@example.com", false,
                        "+15550000001", false, "invalid-device-token", false,
                        "America/New_York", "en-US", null, null, now, now),
                new Recipient("demo-accepted", "Vikram Iyer", "accepted-vikram@example.com", false,
                        "+19990001111", false, "accepted-device-vikram", false,
                        "Asia/Kolkata", "en-IN", null, null, now, now)
        );
        int seeded = 0;
        for (Recipient recipient : demoRecipients) {
            if (recipientRepository.findById(recipient.id()).isEmpty()) {
                recipientRepository.insert(recipient);
                seeded++;
            }
        }
        if (seeded > 0) {
            log.info("Seeded {} demo recipients", seeded);
        }
    }
}
