package io.github.notificationengine;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ExpiryAndRetryIntegrationTest extends IntegrationTestBase {

    @Test
    void retryThatWouldLandAfterExpiryFallsBackImmediately() {
        recipient("e1", "ok@example.com", "+15550000002", null); // SMS always retryable, email works
        Instant t0 = clock.instant();

        Notification created = create("idem-exp-retry", "e1", "order-shipped", orderShippedVariables(),
                null, null, null, t0.plusSeconds(4));
        NotificationService.NotificationDetail detail = drainUntilTerminal(created.getId());

        // A 5s retry would land after the 4s expiry, so the engine falls back to email right away.
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(detail.notification().getCompletedAt()).isEqualTo(t0);
        assertThat(detail.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus,
                        NotificationAttempt::getAttemptNumber)
                .containsExactly(
                        Tuple.tuple(Channel.PUSH, AttemptStatus.SKIPPED, 1),
                        Tuple.tuple(Channel.SMS, AttemptStatus.FAILED, 1),
                        Tuple.tuple(Channel.EMAIL, AttemptStatus.DELIVERED, 1));
        assertThat(detail.events()).extracting(e -> e.eventType())
                .contains(EventType.FALLBACK_STARTED)
                .doesNotContain(EventType.RETRY_SCHEDULED);
        assertThat(detail.events().stream()
                .filter(e -> e.eventType() == EventType.FALLBACK_STARTED)
                .findFirst().orElseThrow().message())
                .contains("SMS", "EMAIL", "RETRYABLE_FAILURE", "SMS_TEMPORARILY_UNAVAILABLE");
    }

    @Test
    void queuedRetryExpiresBeforeTheNextAttempt() {
        recipient("e2", "ok@example.com", "+15550000002", null);
        Instant t0 = clock.instant();

        Notification created = create("idem-exp-queued", "e2", "order-shipped", orderShippedVariables(),
                null, null, null, t0.plusSeconds(6));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail queued = notificationService.getDetail(created.getId());
        assertThat(queued.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(queued.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(5));
        assertThat(queued.notification().getCurrentStepIndex()).isEqualTo(1);
        assertThat(queued.notification().getAttemptsOnCurrentStep()).isEqualTo(1);
        assertThat(queued.events()).extracting(e -> e.eventType()).contains(EventType.RETRY_SCHEDULED);

        // The worker was unavailable past the retry time and past expiry.
        clock.set(t0.plusSeconds(7));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail failed = notificationService.getDetail(created.getId());
        assertThat(failed.notification().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(failed.notification().getFailureCode()).isEqualTo("EXPIRED");
        assertThat(failed.notification().getWinningChannel()).isNull();
        assertThat(failed.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus)
                .containsExactly(
                        Tuple.tuple(Channel.PUSH, AttemptStatus.SKIPPED),
                        Tuple.tuple(Channel.SMS, AttemptStatus.FAILED));
        assertThat(failed.events()).extracting(e -> e.eventType())
                .contains(EventType.NOTIFICATION_FAILED)
                .doesNotContain(EventType.FALLBACK_STARTED);
        assertThat(notificationProcessor.processDue()).isZero();
    }

    @Test
    void scheduledNotificationThatExpiredBeforeProcessingFailsWithoutAttempts() {
        recipient("e3", "ok@example.com", "+15551234567", "device-1");
        Instant t0 = clock.instant();

        Notification created = create("idem-exp-scheduled", "e3", "order-shipped", orderShippedVariables(),
                null, null, t0.plusSeconds(10), t0.plusSeconds(20));
        assertThat(notificationProcessor.processDue()).isZero();

        clock.set(t0.plusSeconds(25));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail failed = notificationService.getDetail(created.getId());
        assertThat(failed.notification().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(failed.notification().getFailureCode()).isEqualTo("EXPIRED");
        assertThat(failed.notification().getCompletedAt()).isEqualTo(t0.plusSeconds(25));
        assertThat(failed.attempts()).isEmpty();
        assertThat(failed.events()).extracting(e -> e.eventType())
                .containsExactly(EventType.NOTIFICATION_ACCEPTED, EventType.NOTIFICATION_FAILED);
        assertThat(failed.events().get(1).message()).contains("EXPIRED");
        assertThat(notificationProcessor.processDue()).isZero();
    }

    @Test
    void retryOnLastAttemptAdvancesImmediatelyWhenAnotherStepRemains() {
        recipient("e4", "ok@example.com", "+15550000002", null);
        Instant t0 = clock.instant();

        Notification created = create("idem-max-attempts", "e4", "order-shipped", orderShippedVariables());
        // First pass: push skipped, SMS attempt 1 fails; retry scheduled at t0 + 5s.
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        assertThat(notificationService.getDetail(created.getId()).notification().getNextRunAt())
                .isEqualTo(t0.plusSeconds(5));

        // Second pass at t0 + 5s: SMS attempt 2 fails and SMS retries are exhausted -> email is queued.
        clock.set(t0.plusSeconds(5));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail afterSms = notificationService.getDetail(created.getId());
        assertThat(afterSms.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(afterSms.notification().getCurrentStepIndex()).isEqualTo(2);
        assertThat(afterSms.notification().getAttemptsOnCurrentStep()).isZero();
        assertThat(afterSms.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(5));
        assertThat(afterSms.attempts()).filteredOn(a -> a.getStatus() != AttemptStatus.SKIPPED)
                .extracting(NotificationAttempt::getChannel, NotificationAttempt::getAttemptNumber,
                        NotificationAttempt::getErrorCode)
                .containsExactly(
                        Tuple.tuple(Channel.SMS, 1, "SMS_TEMPORARILY_UNAVAILABLE"),
                        Tuple.tuple(Channel.SMS, 2, "SMS_TEMPORARILY_UNAVAILABLE"));

        // Third pass: email delivers in the same clock instant.
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail delivered = notificationService.getDetail(created.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(delivered.notification().getCompletedAt()).isEqualTo(t0.plusSeconds(5));
        assertThat(delivered.attempts().get(3).getChannel()).isEqualTo(Channel.EMAIL);
        assertThat(delivered.attempts().get(3).getStatus()).isEqualTo(AttemptStatus.DELIVERED);
        assertThat(delivered.events().stream().filter(e -> e.eventType() == EventType.RETRY_SCHEDULED).count())
                .isEqualTo(1);
        assertThat(delivered.events().stream().filter(e -> e.eventType() == EventType.FALLBACK_STARTED).count())
                .isEqualTo(1);
    }

    @Test
    void rateLimitRetryHintIsHonoredWhenItFitsBeforeExpiry() {
        // SMS rate limit hint is 2s, while normal SMS retry delay is 5s. With a 3s expiry the
        // rate limit hint fits, so the retry is queued rather than falling back.
        recipient("e5", "ok@example.com", "+18885551234", null);
        Instant t0 = clock.instant();

        Notification created = create("idem-rate-fits", "e5", "order-shipped", orderShippedVariables(),
                null, null, null, t0.plusSeconds(3));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail queued = notificationService.getDetail(created.getId());
        assertThat(queued.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(queued.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(2));
        assertThat(queued.events()).extracting(e -> e.eventType()).contains(EventType.RETRY_SCHEDULED);

        clock.set(t0.plusSeconds(2));
        NotificationService.NotificationDetail delivered = drainUntilTerminal(created.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
    }

    @Test
    void expiredNotificationCannotBeCancelled() {
        recipient("e6", "ok@example.com", "+15551234567", "device-1");
        Instant t0 = clock.instant();
        Notification created = create("idem-exp-cancel", "e6", "order-shipped", orderShippedVariables(),
                null, null, null, t0.plusSeconds(5));
        clock.set(t0.plusSeconds(10));
        notificationProcessor.processDue();
        assertThat(notificationService.getDetail(created.getId()).notification().getStatus())
                .isEqualTo(NotificationStatus.FAILED);

        var error = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> notificationService.cancel(created.getId()),
                io.github.notificationengine.api.ApiException.class);
        assertThat(error.status()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("CANNOT_CANCEL");
    }
}
