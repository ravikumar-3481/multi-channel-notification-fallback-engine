package io.github.notificationengine.service;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.ResolvedStep;
import io.github.notificationengine.repository.AttemptRepository;
import io.github.notificationengine.repository.EventRepository;
import io.github.notificationengine.util.TextUtils;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Shared state transitions used by both the background worker and the receipt handler.
 * Methods mutate the in-memory aggregate and append audit events + metrics; persisting the
 * notification row is the caller's responsibility (so the caller controls transaction and
 * lease release semantics).
 */
@Component
public class NotificationWorkflow {

    private final AttemptRepository attemptRepository;
    private final EventRepository eventRepository;
    private final NotificationMetrics metrics;

    public NotificationWorkflow(AttemptRepository attemptRepository, EventRepository eventRepository,
                                NotificationMetrics metrics) {
        this.attemptRepository = attemptRepository;
        this.eventRepository = eventRepository;
        this.metrics = metrics;
    }

    /**
     * Moves to the next step in the plan after a failed step. If no steps remain the notification
     * is marked FAILED. On success the notification is QUEUED for immediate evaluation at step
     * {@code currentStepIndex + 1}; the caller retains any worker lease.
     *
     * @return true when another step is available, false when the notification reached FAILED.
     */
    public boolean advanceStep(Notification n, Instant now, String detail, String reasonCategory) {
        List<ResolvedStep> plan = n.getPlan();
        int fromIndex = n.getCurrentStepIndex();
        Channel from = fromIndex >= 0 && fromIndex < plan.size() ? plan.get(fromIndex).channel() : null;
        int nextIndex = fromIndex + 1;

        n.setCurrentStepIndex(nextIndex);
        n.setAttemptsOnCurrentStep(0);
        n.setUpdatedAt(now);

        if (nextIndex >= plan.size()) {
            String message = TextUtils.truncate("All fallback channels exhausted. Last failure (" + reasonCategory
                    + " on " + from + "): " + detail, 900);
            n.fail("ALL_CHANNELS_EXHAUSTED", message, now);
            eventRepository.insert(n.getId(), EventType.NOTIFICATION_FAILED, null, null, from, message, now);
            metrics.notificationCompleted(NotificationStatus.FAILED, null, "ALL_CHANNELS_EXHAUSTED");
            return false;
        }

        Channel next = plan.get(nextIndex).channel();
        n.setStatus(NotificationStatus.QUEUED);
        n.setNextRunAt(now);
        eventRepository.insert(n.getId(), EventType.FALLBACK_STARTED, nextIndex, null, next,
                TextUtils.truncate("Fallback from " + from + " to " + next + " (step " + (nextIndex + 1)
                        + "/" + plan.size() + ", " + reasonCategory + ": " + detail + ")", 1000), now);
        metrics.fallback(from, next, reasonCategory);
        return true;
    }

    /**
     * Called when the plan cursor has moved past the last step due to skips. If no dispatch
     * attempt was ever made the notification is SUPPRESSED, otherwise it is FAILED.
     */
    public void finishExhausted(Notification n, Instant now) {
        boolean hadDispatchAttempt = attemptRepository.countDispatchAttempts(n.getId()) > 0;
        if (!hadDispatchAttempt) {
            n.markTerminal(NotificationStatus.SUPPRESSED, "NO_ELIGIBLE_CHANNEL",
                    "Recipient has no reachable channel in the fallback plan", now);
            n.setUpdatedAt(now);
            eventRepository.insert(n.getId(), EventType.NOTIFICATION_SUPPRESSED, null, null, null,
                    "No eligible channels remained in the fallback plan", now);
            metrics.notificationCompleted(NotificationStatus.SUPPRESSED, null, "NO_ELIGIBLE_CHANNEL");
        } else {
            n.fail("ALL_CHANNELS_EXHAUSTED", "All fallback channels failed or became unavailable", now);
            n.setUpdatedAt(now);
            eventRepository.insert(n.getId(), EventType.NOTIFICATION_FAILED, null, null, null,
                    "All fallback channels failed or became unavailable", now);
            metrics.notificationCompleted(NotificationStatus.FAILED, null, "ALL_CHANNELS_EXHAUSTED");
        }
    }

    /** Terminal failure unrelated to a specific plan step (expired, inconsistent state, etc.). */
    public void fail(Notification n, String code, String message, Instant now) {
        String safeMessage = TextUtils.truncate(message, 900);
        n.fail(code, safeMessage, now);
        n.setUpdatedAt(now);
        eventRepository.insert(n.getId(), EventType.NOTIFICATION_FAILED, null, null, null,
                TextUtils.truncate(code + ": " + safeMessage, 1000), now);
        metrics.notificationCompleted(NotificationStatus.FAILED, null, code);
    }

    /** Marks an attempt as delivered and records the audit events. */
    public void recordDelivered(Notification n, NotificationAttempt attempt, Instant now) {
        attempt.setStatus(AttemptStatus.DELIVERED);
        attempt.setCompletedAt(now);
        attempt.setErrorCode(null);
        attempt.setErrorMessage(null);
        attempt.setUpdatedAt(now);
        n.succeed(attempt.getChannel(), attempt.getId(), now);
        n.setUpdatedAt(now);
        eventRepository.insert(n.getId(), EventType.ATTEMPT_DELIVERED, attempt.getStepIndex(), attempt.getId(),
                attempt.getChannel(), "Delivered via " + attempt.getChannel() + " on attempt "
                        + attempt.getAttemptNumber(), now);
        eventRepository.insert(n.getId(), EventType.NOTIFICATION_SUCCEEDED, attempt.getStepIndex(), attempt.getId(),
                attempt.getChannel(), "Notification delivered via " + attempt.getChannel(), now);
        metrics.notificationCompleted(NotificationStatus.SUCCEEDED, attempt.getChannel(), null);
    }
}
