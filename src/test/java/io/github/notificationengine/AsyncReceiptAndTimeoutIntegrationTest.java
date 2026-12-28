package io.github.notificationengine;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.ReceiptStatus;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.service.ReceiptService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncReceiptAndTimeoutIntegrationTest extends IntegrationTestBase {

    private Notification createPushAccepted() {
        recipient("a1", null, "+15550002001", "accepted-device");
        return create("idem-" + System.nanoTime(), "a1", "order-shipped", orderShippedVariables());
    }

    @Test
    void confirmationTimeoutFallsBackToSmsInTheSameLease() {
        Notification n = createPushAccepted();
        Instant t0 = clock.instant();

        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail waiting = notificationService.getDetail(n.getId());
        assertThat(waiting.notification().getStatus()).isEqualTo(NotificationStatus.AWAITING_RECEIPT);
        assertThat(waiting.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(15));
        NotificationAttempt push = waiting.attempts().get(0);
        assertThat(push.getStatus()).isEqualTo(AttemptStatus.ACCEPTED);
        assertThat(push.getProviderMessageId()).startsWith("sim-push-");
        assertThat(push.getConfirmationDeadline()).isEqualTo(t0.plusSeconds(15));
        assertThat(notificationProcessor.processDue()).isZero();

        clock.advance(Duration.ofSeconds(15));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail delivered = notificationService.getDetail(n.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(delivered.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, AttemptStatus.TIMED_OUT),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.DELIVERED));
        assertThat(delivered.attempts().get(0).getErrorCode()).isEqualTo("CONFIRMATION_TIMEOUT");
        assertThat(delivered.events()).extracting(e -> e.eventType())
                .contains(EventType.ATTEMPT_ACCEPTED, EventType.ATTEMPT_TIMED_OUT,
                        EventType.FALLBACK_STARTED, EventType.NOTIFICATION_SUCCEEDED);
    }

    @Test
    void deliveredReceiptBeforeDeadlineSucceedsAndPreventsFallback() {
        Notification n = createPushAccepted();
        notificationProcessor.processDue();
        NotificationAttempt push = notificationService.getDetail(n.getId()).attempts().get(0);

        ReceiptService.ReceiptResult result = receiptService.handle(Channel.PUSH,
                new ReceiptService.ReceiptCommand(push.getProviderMessageId(), ReceiptStatus.DELIVERED, null, null));
        assertThat(result.applied()).isTrue();
        assertThat(result.notificationChanged()).isTrue();
        assertThat(result.reason()).isEqualTo("DELIVERED");
        assertThat(result.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(result.notification().getWinningChannel()).isEqualTo(Channel.PUSH);
        assertThat(result.notification().getWinningAttemptId()).isEqualTo(push.getId());

        ReceiptService.ReceiptResult replay = receiptService.handle(Channel.PUSH,
                new ReceiptService.ReceiptCommand(push.getProviderMessageId(), ReceiptStatus.DELIVERED, null, null));
        assertThat(replay.applied()).isFalse();
        assertThat(replay.reason()).isEqualTo("ALREADY_DELIVERED");
        assertThat(replay.notificationChanged()).isFalse();

        clock.advance(Duration.ofSeconds(20));
        assertThat(notificationProcessor.processDue()).isZero();
        NotificationService.NotificationDetail detail = notificationService.getDetail(n.getId());
        assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(detail.attempts()).hasSize(1);
        assertThat(detail.attempts().get(0).getStatus()).isEqualTo(AttemptStatus.DELIVERED);
        assertThat(detail.events()).extracting(e -> e.eventType()).contains(EventType.RECEIPT_APPLIED);
    }

    @Test
    void failedReceiptImmediatelyQueuesFallback() {
        Notification n = createPushAccepted();
        notificationProcessor.processDue();
        NotificationAttempt push = notificationService.getDetail(n.getId()).attempts().get(0);
        Instant receiptTime = clock.instant();

        ReceiptService.ReceiptResult result = receiptService.handle(Channel.PUSH,
                new ReceiptService.ReceiptCommand(push.getProviderMessageId(), ReceiptStatus.FAILED,
                        "PUSH_UNDELIVERABLE", "Device rejected the push"));
        assertThat(result.applied()).isTrue();
        assertThat(result.notificationChanged()).isTrue();
        assertThat(result.reason()).isEqualTo("FALLBACK_SCHEDULED");
        assertThat(result.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(result.notification().getCurrentStepIndex()).isEqualTo(1);
        assertThat(result.notification().getAttemptsOnCurrentStep()).isZero();
        assertThat(result.notification().getNextRunAt()).isEqualTo(receiptTime);

        ReceiptService.ReceiptResult replay = receiptService.handle(Channel.PUSH,
                new ReceiptService.ReceiptCommand(push.getProviderMessageId(), ReceiptStatus.FAILED,
                        "PUSH_UNDELIVERABLE", "Device rejected the push"));
        assertThat(replay.applied()).isFalse();
        assertThat(replay.reason()).isEqualTo("ALREADY_FAILED");

        NotificationService.NotificationDetail delivered = drainUntilTerminal(n.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(delivered.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus,
                        NotificationAttempt::getErrorCode)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, AttemptStatus.FAILED, "PUSH_UNDELIVERABLE"),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.DELIVERED, null));
    }

    @Test
    void lateDeliveryReceiptPromotesNotificationWaitingOnLaterChannel() {
        recipient("a4", "accepted-mail@example.com", null, "accepted-device");
        Notification n = create("idem-late", "a4", "order-shipped", orderShippedVariables());

        notificationProcessor.processDue();
        NotificationAttempt push = notificationService.getDetail(n.getId()).attempts().get(0);
        assertThat(push.getStatus()).isEqualTo(AttemptStatus.ACCEPTED);

        clock.advance(Duration.ofSeconds(15));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail waitingOnEmail = notificationService.getDetail(n.getId());
        assertThat(waitingOnEmail.notification().getStatus()).isEqualTo(NotificationStatus.AWAITING_RECEIPT);
        assertThat(waitingOnEmail.notification().getCurrentStepIndex()).isEqualTo(2);
        assertThat(waitingOnEmail.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, AttemptStatus.TIMED_OUT),
                        org.assertj.core.groups.Tuple.tuple(Channel.SMS, AttemptStatus.SKIPPED),
                        org.assertj.core.groups.Tuple.tuple(Channel.EMAIL, AttemptStatus.ACCEPTED));
        NotificationAttempt email = waitingOnEmail.attempts().get(2);

        ReceiptService.ReceiptResult late = receiptService.handle(Channel.PUSH,
                new ReceiptService.ReceiptCommand(push.getProviderMessageId(), ReceiptStatus.DELIVERED, null, null));
        assertThat(late.applied()).isTrue();
        assertThat(late.notificationChanged()).isTrue();
        assertThat(late.reason()).isEqualTo("LATE_DELIVERY_PROMOTED");
        assertThat(late.attempt().getStatus()).isEqualTo(AttemptStatus.DELIVERED);
        assertThat(late.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(late.notification().getWinningChannel()).isEqualTo(Channel.PUSH);
        assertThat(late.notification().getWinningAttemptId()).isEqualTo(push.getId());

        NotificationService.NotificationDetail detail = notificationService.getDetail(n.getId());
        assertThat(detail.events()).extracting(e -> e.eventType()).contains(EventType.RECEIPT_LATE_DELIVERY);

        ReceiptService.ReceiptResult emailReceipt = receiptService.handle(Channel.EMAIL,
                new ReceiptService.ReceiptCommand(email.getProviderMessageId(), ReceiptStatus.DELIVERED, null, null));
        assertThat(emailReceipt.applied()).isTrue();
        assertThat(emailReceipt.notificationChanged()).isFalse();
        assertThat(emailReceipt.reason()).isEqualTo("ALREADY_SUCCEEDED");

        clock.advance(Duration.ofSeconds(200));
        assertThat(notificationProcessor.processDue()).isZero();
        NotificationService.NotificationDetail after = notificationService.getDetail(n.getId());
        assertThat(after.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(after.notification().getWinningChannel()).isEqualTo(Channel.PUSH);
        assertThat(after.attempts()).extracting(NotificationAttempt::getStatus)
                .containsExactly(AttemptStatus.DELIVERED, AttemptStatus.SKIPPED, AttemptStatus.DELIVERED);
    }

    @Test
    void expiryWinsOverConfirmationTimeoutAndPreventsFallback() {
        recipient("a5", "accepted-expiry@example.com", null, "device-token");
        Instant t0 = clock.instant();
        Notification n = create("idem-expiry", "a5", "weekly-digest", digestVariables(),
                null, null, null, t0.plusSeconds(10));

        notificationProcessor.processDue();
        NotificationService.NotificationDetail waiting = notificationService.getDetail(n.getId());
        assertThat(waiting.notification().getStatus()).isEqualTo(NotificationStatus.AWAITING_RECEIPT);
        assertThat(waiting.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(10));
        assertThat(waiting.attempts().get(0).getConfirmationDeadline()).isEqualTo(t0.plusSeconds(300));

        clock.advance(Duration.ofSeconds(10));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail expired = notificationService.getDetail(n.getId());
        assertThat(expired.notification().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(expired.notification().getFailureCode()).isEqualTo("EXPIRED");
        assertThat(expired.notification().getCurrentStepIndex()).isZero();
        assertThat(expired.attempts()).hasSize(1);
        assertThat(expired.attempts().get(0).getStatus()).isEqualTo(AttemptStatus.TIMED_OUT);
        assertThat(expired.attempts().get(0).getErrorCode()).isEqualTo("NOTIFICATION_EXPIRED");
        assertThat(expired.events()).extracting(e -> e.eventType())
                .doesNotContain(EventType.FALLBACK_STARTED);
        assertThat(notificationProcessor.processDue()).isZero();
    }

    @Test
    void receiptForCancelledNotificationUpdatesAttemptButKeepsCancelledStatus() {
        Notification n = createPushAccepted();
        notificationProcessor.processDue();
        NotificationAttempt push = notificationService.getDetail(n.getId()).attempts().get(0);

        NotificationService.NotificationDetail cancelled = notificationService.cancel(n.getId());
        assertThat(cancelled.notification().getStatus()).isEqualTo(NotificationStatus.CANCELLED);

        ReceiptService.ReceiptResult receipt = receiptService.handle(Channel.PUSH,
                new ReceiptService.ReceiptCommand(push.getProviderMessageId(), ReceiptStatus.DELIVERED, null, null));
        assertThat(receipt.applied()).isTrue();
        assertThat(receipt.notificationChanged()).isFalse();
        assertThat(receipt.reason()).isEqualTo("CANCELLED_NOTIFICATION_UNCHANGED");
        assertThat(receipt.attempt().getStatus()).isEqualTo(AttemptStatus.DELIVERED);
        assertThat(receipt.notification().getStatus()).isEqualTo(NotificationStatus.CANCELLED);

        clock.advance(Duration.ofSeconds(20));
        assertThat(notificationProcessor.processDue()).isZero();
    }
}
