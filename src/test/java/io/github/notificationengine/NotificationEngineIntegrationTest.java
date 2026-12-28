package io.github.notificationengine;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationEngineIntegrationTest extends IntegrationTestBase {

    @Test
    void deliversOnPrimaryChannelAndRecordsAuditTrail() {
        recipient("r1", "asha@example.com", "+15551234567", "device-token-1");

        Notification created = create("idem-happy", "r1", "order-shipped", orderShippedVariables());
        assertThat(created.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(created.getPolicyKey()).isEqualTo("TRANSACTIONAL");
        assertThat(created.getPlan()).hasSize(3);
        assertThat(created.getPlan().get(0).channel()).isEqualTo(Channel.PUSH);
        assertThat(created.getPlan().get(0).content().title()).isEqualTo("Order ORD-1001 shipped");

        int claimed = notificationProcessor.processDue();
        assertThat(claimed).isEqualTo(1);

        NotificationService.NotificationDetail detail = notificationService.getDetail(created.getId());
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.PUSH);
        assertThat(detail.notification().getCompletedAt()).isEqualTo(clock.instant());
        assertThat(detail.attempts()).hasSize(1);
        NotificationAttempt attempt = detail.attempts().get(0);
        assertThat(attempt.getStatus()).isEqualTo(AttemptStatus.DELIVERED);
        assertThat(attempt.getDestinationMasked()).startsWith("***").doesNotContain("device-token-1");
        assertThat(attempt.getProviderMessageId()).startsWith("sim-push-");
        assertThat(detail.events()).extracting(e -> e.eventType()).containsExactly(
                EventType.NOTIFICATION_ACCEPTED,
                EventType.ATTEMPT_STARTED,
                EventType.ATTEMPT_DELIVERED,
                EventType.NOTIFICATION_SUCCEEDED
        );
        assertThat(notificationProcessor.processDue()).isZero();
    }

    @Test
    void fallsBackToSmsWhenPushTokenIsPermanentlyRejected() {
        recipient("r2", "neha@example.com", "+15550001001", "invalid-device-token");

        Notification created = create("idem-fallback", "r2", "order-shipped", orderShippedVariables());
        NotificationService.NotificationDetail detail = drainUntilTerminal(created.getId());

        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(detail.attempts()).hasSize(2);
        assertThat(detail.attempts().get(0).getChannel()).isEqualTo(Channel.PUSH);
        assertThat(detail.attempts().get(0).getStatus()).isEqualTo(AttemptStatus.FAILED);
        assertThat(detail.attempts().get(0).getErrorCode()).isEqualTo("PUSH_TOKEN_INVALID");
        assertThat(detail.attempts().get(1).getChannel()).isEqualTo(Channel.SMS);
        assertThat(detail.attempts().get(1).getStatus()).isEqualTo(AttemptStatus.DELIVERED);
        assertThat(detail.events()).extracting(e -> e.eventType())
                .contains(EventType.ATTEMPT_FAILED, EventType.FALLBACK_STARTED, EventType.NOTIFICATION_SUCCEEDED);
        assertThat(detail.events().stream()
                .filter(e -> e.eventType() == EventType.FALLBACK_STARTED)
                .findFirst().orElseThrow().message())
                .contains("PUSH", "SMS", "PERMANENT_FAILURE");
    }

    @Test
    void retriesTransientFailureOnSameChannelUsingBackoff() {
        recipient("r3", null, "+15550000001", null);
        Instant t0 = clock.instant();

        Notification created = create("idem-retry", "r3", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail afterFirst = notificationService.getDetail(created.getId());
        assertThat(afterFirst.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(afterFirst.notification().getCurrentStepIndex()).isEqualTo(1);
        assertThat(afterFirst.notification().getAttemptsOnCurrentStep()).isEqualTo(1);
        assertThat(afterFirst.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(5));
        assertThat(afterFirst.attempts()).extracting(NotificationAttempt::getStatus)
                .containsExactly(AttemptStatus.SKIPPED, AttemptStatus.FAILED);
        assertThat(afterFirst.events()).extracting(e -> e.eventType()).contains(EventType.RETRY_SCHEDULED);

        assertThat(notificationProcessor.processDue()).isZero();
        clock.advance(Duration.ofSeconds(4));
        assertThat(notificationProcessor.processDue()).isZero();
        clock.advance(Duration.ofSeconds(1));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail delivered = notificationService.getDetail(created.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(delivered.attempts()).hasSize(3);
        assertThat(delivered.attempts().get(2).getAttemptNumber()).isEqualTo(2);
        assertThat(delivered.attempts().get(2).getStatus()).isEqualTo(AttemptStatus.DELIVERED);
    }

    @Test
    void exhaustsRetriesThenFallsBackToNextChannel() {
        recipient("r4", "ok@example.com", "+15550000002", null);

        Notification created = create("idem-exhaust", "r4", "order-shipped", orderShippedVariables());
        notificationProcessor.processDue(); // push skipped, SMS attempt 1 fails, retry in 5s
        assertThat(notificationService.getDetail(created.getId()).notification().getAttemptsOnCurrentStep()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(5));
        NotificationService.NotificationDetail detail = drainUntilTerminal(created.getId());

        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(detail.notification().getCurrentStepIndex()).isEqualTo(2);
        assertThat(detail.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, AttemptStatus.SKIPPED),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.FAILED),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.FAILED),
                        org.assertj.core.groups.Tuple.tuple(Channel.EMAIL, AttemptStatus.DELIVERED));
        assertThat(detail.events().stream().filter(e -> e.eventType() == EventType.RETRY_SCHEDULED).count()).isEqualTo(1);
        assertThat(detail.events().stream().filter(e -> e.eventType() == EventType.FALLBACK_STARTED).count()).isEqualTo(1);
    }

    @Test
    void rateLimitHintShortensRetryDelayAndExhaustionFailsTheNotification() {
        recipient("r5", null, "+18885551234", null);
        Instant t0 = clock.instant();

        Notification created = create("idem-rate-limit", "r5", "order-shipped", orderShippedVariables());
        notificationProcessor.processDue();

        NotificationService.NotificationDetail first = notificationService.getDetail(created.getId());
        assertThat(first.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        // Normal SMS retry delay is 5s; the provider's 2s retry-after hint wins.
        assertThat(first.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(2));
        assertThat(first.attempts().get(1).getErrorCode()).isEqualTo("SMS_RATE_LIMITED");

        clock.advance(Duration.ofSeconds(2));
        NotificationService.NotificationDetail failed = drainUntilTerminal(created.getId());
        assertThat(failed.notification().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(failed.notification().getFailureCode()).isEqualTo("ALL_CHANNELS_EXHAUSTED");
        assertThat(failed.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, AttemptStatus.SKIPPED),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.FAILED),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.FAILED),
                        org.assertj.core.groups.Tuple.tuple(Channel.EMAIL, AttemptStatus.SKIPPED));
        assertThat(failed.events()).extracting(e -> e.eventType()).contains(EventType.NOTIFICATION_FAILED);
    }

    @Test
    void skipsOptedOutAndMissingChannelsBeforeDelivering() {
        recipient("r6", "ok@example.com", null, "device-token", Set.of(Channel.PUSH), null, null, "UTC");

        Notification created = create("idem-skip", "r6", "order-shipped", orderShippedVariables());
        assertThat(created.getStatus()).isEqualTo(NotificationStatus.QUEUED);

        NotificationService.NotificationDetail detail = drainUntilTerminal(created.getId());
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(detail.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus,
                        NotificationAttempt::getErrorCode)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, AttemptStatus.SKIPPED, "OPTED_OUT"),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.SKIPPED, "NO_DESTINATION"),
                        org.assertj.core.groups.Tuple.tuple(Channel.EMAIL, AttemptStatus.DELIVERED, null));
        assertThat(detail.notification().getWinningAttemptId()).isEqualTo(detail.attempts().get(2).getId());
    }

    @Test
    void suppressesImmediatelyWhenRecipientHasNoEligibleChannel() {
        recipient("r7", null, null, null, EnumSet.allOf(Channel.class), null, null, "UTC");

        Notification created = create("idem-suppressed", "r7", "order-shipped", orderShippedVariables());
        assertThat(created.getStatus()).isEqualTo(NotificationStatus.SUPPRESSED);
        assertThat(created.getFailureCode()).isEqualTo("NO_ELIGIBLE_CHANNEL");
        assertThat(created.getCompletedAt()).isEqualTo(clock.instant());

        assertThat(notificationProcessor.processDue()).isZero();
        NotificationService.NotificationDetail detail = notificationService.getDetail(created.getId());
        assertThat(detail.attempts()).isEmpty();
        assertThat(detail.events()).extracting(e -> e.eventType()).containsExactly(EventType.NOTIFICATION_SUPPRESSED);
    }

    @Test
    void scheduledNotificationIsEvaluatedAtDueTimeAndSuppressedIfStillUnreachable() {
        recipient("r8", null, null, null);
        Instant scheduledAt = clock.instant().plus(Duration.ofHours(1));

        Notification created = create("idem-scheduled", "r8", "order-shipped", orderShippedVariables(),
                null, null, scheduledAt, null);
        assertThat(created.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(created.getNextRunAt()).isEqualTo(scheduledAt);
        assertThat(notificationProcessor.processDue()).isZero();

        clock.advance(Duration.ofHours(1));
        NotificationService.NotificationDetail detail = drainUntilTerminal(created.getId());
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUPPRESSED);
        assertThat(detail.notification().getFailureCode()).isEqualTo("NO_ELIGIBLE_CHANNEL");
        assertThat(detail.attempts()).hasSize(3).allMatch(a -> a.getStatus() == AttemptStatus.SKIPPED);
        assertThat(detail.events()).extracting(e -> e.eventType())
                .contains(EventType.STEP_SKIPPED, EventType.NOTIFICATION_SUPPRESSED);
    }

    @Test
    void cancellingQueuedNotificationIsIdempotentAndStopsAllWork() {
        recipient("r9", "ok@example.com", "+15551234567", "device-token");
        Notification created = create("idem-cancel", "r9", "order-shipped", orderShippedVariables(),
                null, null, clock.instant().plus(Duration.ofHours(1)), null);

        NotificationService.NotificationDetail cancelled = notificationService.cancel(created.getId());
        assertThat(cancelled.notification().getStatus()).isEqualTo(NotificationStatus.CANCELLED);
        assertThat(cancelled.notification().getFailureCode()).isEqualTo("CANCELLED_BY_CLIENT");
        assertThat(cancelled.events().stream().filter(e -> e.eventType() == EventType.NOTIFICATION_CANCELLED).count())
                .isEqualTo(1);

        NotificationService.NotificationDetail again = notificationService.cancel(created.getId());
        assertThat(again.notification().getStatus()).isEqualTo(NotificationStatus.CANCELLED);
        assertThat(again.events().stream().filter(e -> e.eventType() == EventType.NOTIFICATION_CANCELLED).count())
                .isEqualTo(1);

        clock.advance(Duration.ofHours(2));
        assertThat(notificationProcessor.processDue()).isZero();
        assertThat(notificationService.getDetail(created.getId()).attempts()).isEmpty();
    }
}
