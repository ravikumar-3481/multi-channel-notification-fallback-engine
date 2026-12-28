package io.github.notificationengine.support;

import io.github.notificationengine.channel.ChannelGateway;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.Priority;
import io.github.notificationengine.domain.Recipient;
import io.github.notificationengine.repository.AttemptRepository;
import io.github.notificationengine.repository.NotificationRepository;
import io.github.notificationengine.service.NotificationProcessor;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.service.ReceiptService;
import io.github.notificationengine.service.RecipientService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalTime;
import java.util.Map;
import java.util.Set;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
@Import(TestClockConfig.class)
public abstract class IntegrationTestBase {

    @Autowired protected MutableClock clock;
    @Autowired protected JdbcTemplate jdbcTemplate;
    @Autowired protected NotificationService notificationService;
    @Autowired protected NotificationProcessor notificationProcessor;
    @Autowired protected ReceiptService receiptService;
    @Autowired protected RecipientService recipientService;
    @Autowired protected NotificationRepository notificationRepository;
    @Autowired protected AttemptRepository attemptRepository;
    @Autowired protected ChannelGateway channelGateway;

    @BeforeEach
    void resetDatabaseAndClock() {
        clock.set(TestClockConfig.DEFAULT_NOW);
        jdbcTemplate.execute("DELETE FROM notification_events");
        jdbcTemplate.execute("DELETE FROM notification_attempts");
        jdbcTemplate.execute("DELETE FROM notifications");
        jdbcTemplate.execute("DELETE FROM recipients");
        channelGateway.resetCircuitBreakers();
    }

    protected Recipient recipient(String id, String email, String phone, String pushToken) {
        return recipient(id, email, phone, pushToken, Set.of(), null, null, "UTC");
    }

    protected Recipient recipient(String id, String email, String phone, String pushToken,
                                  Set<Channel> optedOut, LocalTime quietStart, LocalTime quietEnd, String timezone) {
        return recipientService.upsert(id, new RecipientService.UpsertRecipient(
                "Test " + id, email, phone, pushToken, timezone, "en", quietStart, quietEnd, optedOut));
    }

    protected Notification create(String idempotencyKey, String recipientId, String templateKey,
                                  Map<String, String> variables) {
        return create(idempotencyKey, recipientId, templateKey, variables, null, null, null, null);
    }

    protected Notification create(String idempotencyKey, String recipientId, String templateKey,
                                  Map<String, String> variables, Priority priority, String policyKey,
                                  Instant scheduledAt, Instant expiresAt) {
        return notificationService.create(new NotificationService.CreateNotificationCommand(
                idempotencyKey, recipientId, templateKey, variables, priority, policyKey, scheduledAt, expiresAt
        )).notification();
    }

    protected Map<String, String> orderShippedVariables() {
        return Map.of("name", "Asha", "orderId", "ORD-1001", "trackingUrl", "https://track.example/ORD-1001");
    }

    protected Map<String, String> otpVariables() {
        return Map.of("name", "Asha", "code", "482913", "purpose", "login");
    }

    protected Map<String, String> digestVariables() {
        return Map.of("name", "Asha", "highlights", "3 new updates", "unsubscribeUrl", "https://example.com/unsub");
    }

    /** Runs the worker repeatedly until the notification is terminal or no more rounds are useful. */
    protected NotificationService.NotificationDetail drainUntilTerminal(String notificationId) {
        for (int i = 0; i < 12; i++) {
            notificationProcessor.processDue();
            NotificationService.NotificationDetail detail = notificationService.getDetail(notificationId);
            if (detail.notification().getStatus().isTerminal()) {
                return detail;
            }
        }
        return notificationService.getDetail(notificationId);
    }

    protected NotificationService.NotificationDetail drainUntilStatus(String notificationId, NotificationStatus status) {
        for (int i = 0; i < 8; i++) {
            NotificationService.NotificationDetail detail = notificationService.getDetail(notificationId);
            if (detail.notification().getStatus() == status) {
                return detail;
            }
            notificationProcessor.processDue();
        }
        return notificationService.getDetail(notificationId);
    }
}
