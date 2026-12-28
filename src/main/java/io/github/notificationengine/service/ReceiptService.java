package io.github.notificationengine.service;

import io.github.notificationengine.api.ApiException;
import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.ReceiptStatus;
import io.github.notificationengine.repository.AttemptRepository;
import io.github.notificationengine.repository.EventRepository;
import io.github.notificationengine.repository.NotificationRepository;
import io.github.notificationengine.util.TextUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * Applies asynchronous provider delivery receipts.
 *
 * <p>Normal path: an ACCEPTED attempt receives DELIVERED (notification succeeds) or FAILED
 * (notification advances to the next fallback step immediately). Late DELIVERED receipts are
 * also honored for TIMED_OUT attempts and promote active or failed notifications to SUCCEEDED,
 * because delivery is the ground truth we care about; cancelled notifications keep their status.
 * Receipts are idempotent: replayed or non-applicable receipts return {@code applied=false}.</p>
 */
@Service
public class ReceiptService {

    private final NotificationRepository notificationRepository;
    private final AttemptRepository attemptRepository;
    private final EventRepository eventRepository;
    private final NotificationWorkflow workflow;
    private final NotificationMetrics metrics;
    private final Clock clock;

    public ReceiptService(
            NotificationRepository notificationRepository,
            AttemptRepository attemptRepository,
            EventRepository eventRepository,
            NotificationWorkflow workflow,
            NotificationMetrics metrics,
            Clock clock
    ) {
        this.notificationRepository = notificationRepository;
        this.attemptRepository = attemptRepository;
        this.eventRepository = eventRepository;
        this.workflow = workflow;
        this.metrics = metrics;
        this.clock = clock;
    }

    public record ReceiptCommand(String providerMessageId, ReceiptStatus status, String errorCode, String errorMessage) {
    }

    public record ReceiptResult(
            NotificationAttempt attempt,
            Notification notification,
            boolean applied,
            boolean notificationChanged,
            String reason
    ) {
    }

    @Transactional
    public ReceiptResult handle(Channel channel, ReceiptCommand command) {
        if (command.status() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RECEIPT", "status is required");
        }
        NotificationAttempt found = attemptRepository
                .findByProviderMessageId(channel, command.providerMessageId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RECEIPT_UNKNOWN_MESSAGE",
                        "No attempt found for provider message id on channel " + channel));

        // Lock order is always notification first, then attempt (same as the worker).
        Notification n = notificationRepository.findByIdForUpdate(found.getNotificationId())
                .orElseThrow(() -> new IllegalStateException("Attempt references missing notification"));
        NotificationAttempt attempt = attemptRepository.findByIdForUpdate(found.getId())
                .orElseThrow(() -> new IllegalStateException("Attempt disappeared while locking"));
        Instant now = clock.instant();

        if (command.status() == ReceiptStatus.DELIVERED) {
            return handleDelivered(channel, attempt, n, now);
        }
        return handleFailed(channel, attempt, n, command, now);
    }

    private ReceiptResult handleDelivered(Channel channel, NotificationAttempt attempt, Notification n, Instant now) {
        if (attempt.getStatus() == AttemptStatus.DELIVERED) {
            return notApplied(channel, attempt, n, "ALREADY_DELIVERED");
        }
        if (attempt.getStatus() != AttemptStatus.ACCEPTED && attempt.getStatus() != AttemptStatus.TIMED_OUT) {
            return notApplied(channel, attempt, n, "ATTEMPT_STATUS_" + attempt.getStatus());
        }

        boolean wasTimedOut = attempt.getStatus() == AttemptStatus.TIMED_OUT;
        NotificationStatus statusBefore = n.getStatus();
        boolean onTimeForCurrentStep = statusBefore == NotificationStatus.AWAITING_RECEIPT
                && n.getCurrentStepIndex() == attempt.getStepIndex()
                && !wasTimedOut;

        attempt.setStatus(AttemptStatus.DELIVERED);
        attempt.setCompletedAt(now);
        attempt.setErrorCode(null);
        attempt.setErrorMessage(null);
        attempt.setUpdatedAt(now);
        attemptRepository.update(attempt);
        eventRepository.insert(n.getId(), EventType.RECEIPT_APPLIED, attempt.getStepIndex(), attempt.getId(),
                attempt.getChannel(), "Delivery receipt received from " + channel + " provider for attempt "
                        + attempt.getAttemptNumber(), now);

        boolean promoted = false;
        if (statusBefore == NotificationStatus.AWAITING_RECEIPT
                || statusBefore == NotificationStatus.QUEUED
                || statusBefore == NotificationStatus.FAILED) {
            n.succeed(attempt.getChannel(), attempt.getId(), now);
            n.setUpdatedAt(now);
            notificationRepository.update(n);
            promoted = true;

            if (onTimeForCurrentStep) {
                eventRepository.insert(n.getId(), EventType.NOTIFICATION_SUCCEEDED, attempt.getStepIndex(),
                        attempt.getId(), attempt.getChannel(), "Notification delivered via "
                                + attempt.getChannel() + " (receipt confirmed)", now);
            } else {
                eventRepository.insert(n.getId(), EventType.RECEIPT_LATE_DELIVERY, attempt.getStepIndex(),
                        attempt.getId(), attempt.getChannel(), "Late delivery receipt for "
                                + attempt.getChannel() + " promoted notification from " + statusBefore
                                + " to SUCCEEDED", now);
            }
            metrics.notificationCompleted(NotificationStatus.SUCCEEDED, attempt.getChannel(), null);
        } else {
            String suffix = statusBefore == NotificationStatus.CANCELLED
                    ? "notification remains CANCELLED"
                    : "notification was already " + statusBefore;
            eventRepository.insert(n.getId(), EventType.RECEIPT_APPLIED, attempt.getStepIndex(), attempt.getId(),
                    attempt.getChannel(), "Delivery recorded on attempt; " + suffix, now);
        }

        metrics.receipt(channel, ReceiptStatus.DELIVERED.name(), true);
        String reason = promoted
                ? (onTimeForCurrentStep ? "DELIVERED" : "LATE_DELIVERY_PROMOTED")
                : (statusBefore == NotificationStatus.CANCELLED ? "CANCELLED_NOTIFICATION_UNCHANGED" : "ALREADY_SUCCEEDED");
        return new ReceiptResult(attempt, n, true, promoted, reason);
    }

    private ReceiptResult handleFailed(Channel channel, NotificationAttempt attempt, Notification n,
                                       ReceiptCommand command, Instant now) {
        if (attempt.getStatus() == AttemptStatus.FAILED) {
            return notApplied(channel, attempt, n, "ALREADY_FAILED");
        }
        if (attempt.getStatus() != AttemptStatus.ACCEPTED) {
            return notApplied(channel, attempt, n, "ATTEMPT_STATUS_" + attempt.getStatus());
        }

        String errorCode = TextUtils.hasText(command.errorCode())
                ? TextUtils.truncate(command.errorCode().trim(), 64) : "DELIVERY_FAILED";
        String errorMessage = TextUtils.truncate(
                TextUtils.hasText(command.errorMessage()) ? command.errorMessage().trim()
                        : "Provider reported a delivery failure", 900);

        attempt.setStatus(AttemptStatus.FAILED);
        attempt.setErrorCode(errorCode);
        attempt.setErrorMessage(errorMessage);
        attempt.setCompletedAt(now);
        attempt.setUpdatedAt(now);
        attemptRepository.update(attempt);
        eventRepository.insert(n.getId(), EventType.RECEIPT_APPLIED, attempt.getStepIndex(), attempt.getId(),
                attempt.getChannel(), "Failure receipt from " + channel + " provider: " + errorCode
                        + " - " + errorMessage, now);

        boolean changed = false;
        String reason = "RECORDED_WITHOUT_STATE_CHANGE";
        if (n.getStatus() == NotificationStatus.AWAITING_RECEIPT
                && n.getCurrentStepIndex() == attempt.getStepIndex()) {
            boolean hasNext = workflow.advanceStep(n, now,
                    "delivery failure receipt (" + errorCode + ": " + errorMessage + ")", "RECEIPT_FAILED");
            n.releaseLease();
            n.setUpdatedAt(now);
            notificationRepository.update(n);
            changed = true;
            reason = hasNext ? "FALLBACK_SCHEDULED" : "ALL_CHANNELS_EXHAUSTED";
        }

        metrics.receipt(channel, ReceiptStatus.FAILED.name(), true);
        return new ReceiptResult(attempt, n, true, changed, reason);
    }

    private ReceiptResult notApplied(Channel channel, NotificationAttempt attempt, Notification n, String reason) {
        metrics.receipt(channel, "IGNORED", false);
        return new ReceiptResult(attempt, n, false, false, reason);
    }
}
