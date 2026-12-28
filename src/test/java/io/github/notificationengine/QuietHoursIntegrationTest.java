package io.github.notificationengine;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class QuietHoursIntegrationTest extends IntegrationTestBase {

    private static final LocalTime QUIET_START = LocalTime.of(22, 0);
    private static final LocalTime QUIET_END = LocalTime.of(8, 0);

    private void quietRecipient(String id) {
        recipient(id, "asha@example.com", "+15551234567", "device-1",
                Set.of(), QUIET_START, QUIET_END, "Asia/Kolkata");
    }

    @Test
    void nonCriticalNotificationIsDeferredUntilQuietHoursEnd() {
        quietRecipient("q1");
        clock.set(Instant.parse("2026-01-15T18:00:00Z")); // 23:30 IST, inside 22:00-08:00

        Notification created = create("idem-quiet-1", "q1", "order-shipped", orderShippedVariables());
        assertThat(created.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail deferred = notificationService.getDetail(created.getId());
        Instant quietEnd = Instant.parse("2026-01-16T02:30:00Z"); // 08:00 IST next day
        assertThat(deferred.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(deferred.notification().getNextRunAt()).isEqualTo(quietEnd);
        assertThat(deferred.notification().getLockedBy()).isNull();
        assertThat(deferred.notification().getAttemptsOnCurrentStep()).isZero();
        assertThat(deferred.attempts()).isEmpty();
        assertThat(deferred.events()).extracting(e -> e.eventType())
                .containsExactly(EventType.NOTIFICATION_ACCEPTED, EventType.QUIET_HOURS_DEFERRED);
        assertThat(deferred.events().get(1).message()).contains("Asia/Kolkata", "2026-01-16T02:30:00Z");

        assertThat(notificationProcessor.processDue()).isZero();
        clock.set(quietEnd.minusSeconds(1));
        assertThat(notificationProcessor.processDue()).isZero();

        clock.set(quietEnd);
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail delivered = notificationService.getDetail(created.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.PUSH);
        assertThat(delivered.notification().getCompletedAt()).isEqualTo(quietEnd);
        assertThat(delivered.attempts()).extracting(a -> a.getStatus()).containsExactly(AttemptStatus.DELIVERED);
    }

    @Test
    void criticalNotificationBypassesQuietHours() {
        quietRecipient("q2");
        clock.set(Instant.parse("2026-01-15T18:00:00Z")); // 23:30 IST

        Notification otp = create("idem-quiet-2", "q2", "otp-code", otpVariables());
        assertThat(otp.getPriority()).isEqualTo(io.github.notificationengine.domain.Priority.CRITICAL);
        assertThat(otp.getPriority().bypassesQuietHours()).isTrue();

        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail detail = notificationService.getDetail(otp.getId());
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(detail.attempts()).hasSize(1);
        assertThat(detail.events()).extracting(e -> e.eventType()).doesNotContain(EventType.QUIET_HOURS_DEFERRED);
        assertThat(detail.events()).extracting(e -> e.eventType()).contains(EventType.NOTIFICATION_ACCEPTED);
    }

    @Test
    void notificationThatWouldExpireDuringQuietHoursFailsImmediately() {
        quietRecipient("q3");
        Instant now = Instant.parse("2026-01-15T18:00:00Z");
        clock.set(now);

        // Quiet hours end at 02:30Z the next day, which is after this notification's 19:00Z expiry.
        Notification created = create("idem-quiet-3", "q3", "order-shipped", orderShippedVariables(),
                null, null, null, now.plus(Duration.ofHours(1)));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail failed = notificationService.getDetail(created.getId());
        assertThat(failed.notification().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(failed.notification().getFailureCode()).isEqualTo("EXPIRED");
        assertThat(failed.notification().getFailureMessage()).contains("quiet hours");
        assertThat(failed.notification().getLockedBy()).isNull();
        assertThat(failed.attempts()).isEmpty();
        assertThat(failed.events()).extracting(e -> e.eventType())
                .contains(EventType.NOTIFICATION_FAILED)
                .doesNotContain(EventType.QUIET_HOURS_DEFERRED);
        assertThat(notificationProcessor.processDue()).isZero();
    }

    @Test
    void scheduledNotificationIsEvaluatedWhenDueAndThenDeferredByQuietHours() {
        quietRecipient("q4");
        // Start before quiet hours (20:30 IST) and schedule the notification for 00:00 IST (18:30Z).
        clock.set(Instant.parse("2026-01-15T15:00:00Z"));
        Instant scheduledAt = Instant.parse("2026-01-15T18:30:00Z");

        Notification created = create("idem-quiet-4", "q4", "order-shipped", orderShippedVariables(),
                null, null, scheduledAt, null);
        assertThat(created.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(notificationProcessor.processDue()).isZero();

        clock.set(scheduledAt);
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail deferred = notificationService.getDetail(created.getId());
        assertThat(deferred.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(deferred.notification().getNextRunAt()).isEqualTo(Instant.parse("2026-01-16T02:30:00Z"));
        assertThat(deferred.attempts()).isEmpty();
        assertThat(deferred.events()).extracting(e -> e.eventType())
                .containsExactly(EventType.NOTIFICATION_ACCEPTED, EventType.QUIET_HOURS_DEFERRED);
    }

    @Test
    void quietHoursAreNotAppliedAtTheExactEndInstant() {
        quietRecipient("q5");
        clock.set(Instant.parse("2026-01-16T02:30:00Z")); // 08:00 IST, window is end-exclusive

        Notification created = create("idem-quiet-5", "q5", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail detail = notificationService.getDetail(created.getId());
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.events()).extracting(e -> e.eventType()).doesNotContain(EventType.QUIET_HOURS_DEFERRED);
    }

    @Test
    void recipientWithoutConfiguredQuietHoursIsNeverDeferred() {
        recipient("q6", "asha@example.com", "+15551234567", "device-1");
        clock.set(Instant.parse("2026-01-15T18:00:00Z"));

        Notification created = create("idem-quiet-6", "q6", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        assertThat(notificationService.getDetail(created.getId()).notification().getStatus())
                .isEqualTo(NotificationStatus.SUCCEEDED);
    }
}
