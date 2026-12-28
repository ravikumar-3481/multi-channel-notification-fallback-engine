package io.github.notificationengine.service;

import io.github.notificationengine.channel.ChannelGateway;
import io.github.notificationengine.channel.SendCommand;
import io.github.notificationengine.channel.SendResult;
import io.github.notificationengine.config.EngineProperties;
import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.Recipient;
import io.github.notificationengine.domain.ResolvedStep;
import io.github.notificationengine.domain.SendOutcome;
import io.github.notificationengine.repository.AttemptRepository;
import io.github.notificationengine.repository.EventRepository;
import io.github.notificationengine.repository.NotificationRepository;
import io.github.notificationengine.repository.RecipientRepository;
import io.github.notificationengine.util.DestinationMasker;
import io.github.notificationengine.util.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable workflow worker.
 *
 * <p>Processing a notification that needs a provider call happens in three phases so no database
 * transaction is ever held open during network I/O:</p>
 * <ol>
 *   <li><b>prepare</b> (transaction): claim/lock the row, evaluate quiet hours/expiry, skip
 *       unreachable channels, persist a SENDING attempt and return the send command.</li>
 *   <li><b>send</b> (no transaction): invoke the channel gateway.</li>
 *   <li><b>complete</b> (transaction): verify lease ownership, record the outcome and compute the
 *       next state (delivered, awaiting receipt, retry scheduled, fallback, or failed).</li>
 * </ol>
 *
 * <p>Rows are leased with a fencing token ({@code locked_by}). If a worker stalls past its lease,
 * another worker may recover the notification; the stalled worker's completion is discarded
 * because its token no longer matches. Delivery is therefore at-least-once; provider idempotency
 * keys are derived from notification, step and attempt.</p>
 */
@Component
public class NotificationProcessor {

    private static final Logger log = LoggerFactory.getLogger(NotificationProcessor.class);

    private final NotificationRepository notificationRepository;
    private final AttemptRepository attemptRepository;
    private final RecipientRepository recipientRepository;
    private final EventRepository eventRepository;
    private final ChannelGateway channelGateway;
    private final NotificationWorkflow workflow;
    private final NotificationMetrics metrics;
    private final QuietHoursCalculator quietHoursCalculator;
    private final EngineProperties properties;
    private final Clock clock;
    private final TransactionTemplate txTemplate;
    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);

    public NotificationProcessor(
            NotificationRepository notificationRepository,
            AttemptRepository attemptRepository,
            RecipientRepository recipientRepository,
            EventRepository eventRepository,
            ChannelGateway channelGateway,
            NotificationWorkflow workflow,
            NotificationMetrics metrics,
            QuietHoursCalculator quietHoursCalculator,
            EngineProperties properties,
            Clock clock,
            TransactionTemplate txTemplate
    ) {
        this.notificationRepository = notificationRepository;
        this.attemptRepository = attemptRepository;
        this.recipientRepository = recipientRepository;
        this.eventRepository = eventRepository;
        this.channelGateway = channelGateway;
        this.workflow = workflow;
        this.metrics = metrics;
        this.quietHoursCalculator = quietHoursCalculator;
        this.properties = properties;
        this.clock = clock;
        this.txTemplate = txTemplate;
    }

    /**
     * Claims and processes one batch of due notifications.
     *
     * @return number of notifications claimed by this worker in this call
     */
    public int processDue() {
        Instant now = clock.instant();
        int batchSize = properties.worker().batchSize();
        List<String> candidates = notificationRepository.findDueCandidateIds(now, batchSize);
        if (candidates.isEmpty()) {
            return 0;
        }
        int claimed = 0;
        for (String id : candidates) {
            Instant claimNow = clock.instant();
            String leaseToken = workerId + ":" + UUID.randomUUID();
            Instant leaseUntil = claimNow.plus(properties.worker().leaseDuration());
            if (notificationRepository.tryClaim(id, leaseToken, claimNow, leaseUntil) != 1) {
                continue;
            }
            claimed++;
            try {
                processClaimed(id, leaseToken);
            } catch (RuntimeException ex) {
                metrics.processingError();
                log.error("Unexpected error processing notification id={}; scheduling a later retry", id, ex);
                releaseAfterUnexpectedFailure(id, leaseToken);
            }
        }
        return claimed;
    }

    private void processClaimed(String notificationId, String leaseToken) {
        PreparedSend prepared = prepare(notificationId, leaseToken);
        if (prepared == null) {
            return;
        }
        SendResult result;
        try {
            result = channelGateway.send(prepared.command());
        } catch (RuntimeException ex) {
            log.warn("Channel gateway threw for notification id={} channel={}: {}",
                    notificationId, prepared.command().channel(), ex.toString());
            result = SendResult.retryableFailure("PROVIDER_EXCEPTION", ex.getClass().getSimpleName());
        }
        complete(prepared, result);
    }

    private PreparedSend prepare(String notificationId, String leaseToken) {
        return txTemplate.execute(status -> {
            Notification n = notificationRepository.findByIdForUpdate(notificationId).orElse(null);
            if (n == null) {
                return null;
            }
            if (!leaseToken.equals(n.getLockedBy())) {
                log.debug("Skipping notification id={} because lease token is no longer current", notificationId);
                return null;
            }
            Instant now = clock.instant();

            if (n.getStatus().isTerminal()) {
                n.releaseLease();
                n.setUpdatedAt(now);
                notificationRepository.update(n);
                return null;
            }

            if (n.getStatus() == NotificationStatus.AWAITING_RECEIPT) {
                boolean readyToSend = handleAwaitingReceipt(n, now);
                if (!readyToSend) {
                    notificationRepository.update(n);
                    return null;
                }
            }

            if (n.getStatus() != NotificationStatus.QUEUED) {
                if (leaseToken.equals(n.getLockedBy())) {
                    n.releaseLease();
                }
                n.setUpdatedAt(now);
                notificationRepository.update(n);
                return null;
            }

            if (n.getNextRunAt().isAfter(now)) {
                // Claimed slightly early (for example due to clock skew); release without work.
                n.releaseLease();
                n.setUpdatedAt(now);
                notificationRepository.update(n);
                return null;
            }

            // Crash recovery: an attempt left in SENDING means a previous worker vanished between
            // persisting the attempt and recording the provider outcome. Treat it as an unknown
            // outcome (counted as a retryable failure) so the workflow can never get stuck.
            if (n.hasCurrentStep() && n.getAttemptsOnCurrentStep() > 0) {
                int stepIndex = n.getCurrentStepIndex();
                ResolvedStep currentStep = n.currentStep();
                List<NotificationAttempt> orphans = attemptRepository.findOpenSending(n.getId(), stepIndex);
                for (NotificationAttempt orphan : orphans) {
                    orphan.setStatus(AttemptStatus.FAILED);
                    orphan.setErrorCode("WORKER_LOST");
                    orphan.setErrorMessage("Worker lease expired before the provider outcome was recorded");
                    orphan.setCompletedAt(now);
                    orphan.setUpdatedAt(now);
                    attemptRepository.update(orphan);
                    eventRepository.insert(n.getId(), EventType.ATTEMPT_FAILED, stepIndex, orphan.getId(),
                            orphan.getChannel(), "Attempt outcome unknown (worker lost); counted as a retryable failure", now);
                    metrics.attempt(orphan.getChannel(), "UNKNOWN", Duration.between(orphan.getCreatedAt(), now));
                    log.warn("Recovered orphaned SENDING attempt id={} notificationId={}", orphan.getId(), n.getId());
                }
                if (!orphans.isEmpty() && n.getAttemptsOnCurrentStep() >= currentStep.maxAttempts()) {
                    boolean hasNext = workflow.advanceStep(n, now,
                            "worker lost after all attempts on " + currentStep.channel(), "WORKER_LOST");
                    if (!hasNext) {
                        notificationRepository.update(n);
                        return null;
                    }
                }
            }

            if (n.getExpiresAt() != null && !now.isBefore(n.getExpiresAt())) {
                workflow.fail(n, "EXPIRED", "Notification expired before delivery", now);
                notificationRepository.update(n);
                return null;
            }

            Recipient recipient = recipientRepository.findById(n.getRecipientId()).orElse(null);
            if (recipient == null) {
                workflow.fail(n, "RECIPIENT_NOT_FOUND", "Recipient record no longer exists", now);
                notificationRepository.update(n);
                return null;
            }

            if (!n.getPriority().bypassesQuietHours() && recipient.hasQuietHours()) {
                Optional<Instant> quietEnd = quietHoursCalculator.activeWindowEnd(
                        now, recipient.zone(), recipient.quietHoursStart(), recipient.quietHoursEnd());
                if (quietEnd.isPresent()) {
                    Instant resumeAt = quietEnd.get();
                    if (n.getExpiresAt() != null && !resumeAt.isBefore(n.getExpiresAt())) {
                        workflow.fail(n, "EXPIRED", "Notification would expire during the recipient's quiet hours", now);
                        notificationRepository.update(n);
                        return null;
                    }
                    n.setNextRunAt(resumeAt);
                    n.setUpdatedAt(now);
                    n.releaseLease();
                    notificationRepository.update(n);
                    eventRepository.insert(n.getId(), EventType.QUIET_HOURS_DEFERRED, null, null, null,
                            "Deferred until quiet hours end at " + resumeAt + " (" + recipient.timezone() + ")", now);
                    return null;
                }
            }

            while (true) {
                if (!n.hasCurrentStep()) {
                    workflow.finishExhausted(n, now);
                    notificationRepository.update(n);
                    return null;
                }
                ResolvedStep step = n.currentStep();
                int stepIndex = n.getCurrentStepIndex();

                if (n.getAttemptsOnCurrentStep() >= step.maxAttempts()) {
                    boolean hasNext = workflow.advanceStep(n, now,
                            "all retry attempts used on " + step.channel(), "RETRIES_EXHAUSTED");
                    if (!hasNext) {
                        notificationRepository.update(n);
                        return null;
                    }
                    continue;
                }

                Optional<String> ineligibility = recipient.ineligibilityReason(step.channel());
                if (ineligibility.isPresent()) {
                    int attemptNumber = n.getAttemptsOnCurrentStep() + 1;
                    String attemptId = UUID.randomUUID().toString();
                    String reason = ineligibility.get();
                    NotificationAttempt skipped = new NotificationAttempt(
                            attemptId, n.getId(), stepIndex, attemptNumber, step.channel(), "n/a",
                            "skip:" + providerIdempotencyKey(n.getId(), stepIndex, attemptNumber),
                            null, AttemptStatus.SKIPPED, reason, skipDescription(reason),
                            null, null, null, now, now);
                    attemptRepository.insert(skipped);
                    eventRepository.insert(n.getId(), EventType.STEP_SKIPPED, stepIndex, attemptId, step.channel(),
                            "Skipped " + step.channel() + ": " + skipDescription(reason), now);
                    metrics.skipped(step.channel(), reason);
                    n.setCurrentStepIndex(stepIndex + 1);
                    n.setAttemptsOnCurrentStep(0);
                    n.setUpdatedAt(now);
                    if (n.getCurrentStepIndex() >= n.getPlan().size()) {
                        workflow.finishExhausted(n, now);
                        notificationRepository.update(n);
                        return null;
                    }
                    continue;
                }

                int attemptNumber = n.getAttemptsOnCurrentStep() + 1;
                String attemptId = UUID.randomUUID().toString();
                String idempotencyKey = providerIdempotencyKey(n.getId(), stepIndex, attemptNumber);
                String destination = recipient.destination(step.channel());
                String maskedDestination = DestinationMasker.mask(step.channel(), destination);
                NotificationAttempt attempt = new NotificationAttempt(
                        attemptId, n.getId(), stepIndex, attemptNumber, step.channel(), maskedDestination,
                        idempotencyKey, null, AttemptStatus.SENDING, null, null,
                        null, null, null, now, now);
                attemptRepository.insert(attempt);

                n.setStatus(NotificationStatus.QUEUED);
                n.setAttemptsOnCurrentStep(attemptNumber);
                n.setNextRunAt(now);
                n.setUpdatedAt(now);
                n.setLockedUntil(now.plus(properties.worker().leaseDuration()));
                notificationRepository.update(n);
                eventRepository.insert(n.getId(), EventType.ATTEMPT_STARTED, stepIndex, attemptId, step.channel(),
                        "Attempt " + attemptNumber + "/" + step.maxAttempts() + " via " + step.channel()
                                + " (step " + (stepIndex + 1) + "/" + n.getPlan().size() + ")", now);

                SendCommand command = new SendCommand(
                        n.getId(), attemptId, idempotencyKey, stepIndex, attemptNumber,
                        recipient.id(), step.channel(), destination, step.content());
                return new PreparedSend(command, leaseToken, now);
            }
        });
    }

    /**
     * Handles a claimed notification in AWAITING_RECEIPT state.
     *
     * @return true when the receipt timed out, the step advanced and the caller should continue
     *         trying to send in the same lease; false when the notification was updated and
     *         should simply be persisted.
     */
    private boolean handleAwaitingReceipt(Notification n, Instant now) {
        int stepIndex = n.getCurrentStepIndex();
        NotificationAttempt attempt = attemptRepository
                .findBySlot(n.getId(), stepIndex, n.getAttemptsOnCurrentStep())
                .orElse(null);
        if (attempt == null || attempt.getStatus() != AttemptStatus.ACCEPTED) {
            log.error("Notification id={} is AWAITING_RECEIPT but attempt slot ({}, {}) is missing or not ACCEPTED",
                    n.getId(), stepIndex, n.getAttemptsOnCurrentStep());
            workflow.fail(n, "ATTEMPT_STATE_INCONSISTENT",
                    "Awaiting receipt but no ACCEPTED attempt was found for the current step", now);
            return false;
        }

        // Expiry wins over confirmation timeout: an expired OTP must not fall back.
        if (n.getExpiresAt() != null && !now.isBefore(n.getExpiresAt())) {
            attempt.setStatus(AttemptStatus.TIMED_OUT);
            attempt.setErrorCode("NOTIFICATION_EXPIRED");
            attempt.setErrorMessage("Notification expired before a delivery receipt arrived");
            attempt.setCompletedAt(now);
            attempt.setUpdatedAt(now);
            attemptRepository.update(attempt);
            eventRepository.insert(n.getId(), EventType.ATTEMPT_TIMED_OUT, stepIndex, attempt.getId(),
                    attempt.getChannel(), "No delivery receipt before notification expiry", now);
            metrics.attempt(attempt.getChannel(), "EXPIRED_AWAITING_RECEIPT",
                    Duration.between(attempt.getCreatedAt(), now));
            workflow.fail(n, "EXPIRED", "Notification expired while awaiting delivery confirmation", now);
            return false;
        }

        Instant deadline = attempt.getConfirmationDeadline();
        if (deadline != null && deadline.isAfter(now)) {
            // Claimed before the confirmation deadline (should be rare). Re-arm the timer.
            Instant wakeAt = n.getExpiresAt() != null && n.getExpiresAt().isBefore(deadline)
                    ? n.getExpiresAt() : deadline;
            n.setNextRunAt(wakeAt);
            n.setUpdatedAt(now);
            n.releaseLease();
            return false;
        }

        attempt.setStatus(AttemptStatus.TIMED_OUT);
        attempt.setErrorCode("CONFIRMATION_TIMEOUT");
        attempt.setErrorMessage("No delivery receipt received before the confirmation deadline");
        attempt.setCompletedAt(now);
        attempt.setUpdatedAt(now);
        attemptRepository.update(attempt);
        eventRepository.insert(n.getId(), EventType.ATTEMPT_TIMED_OUT, stepIndex, attempt.getId(),
                attempt.getChannel(), "No delivery receipt for " + attempt.getChannel()
                        + " before deadline " + deadline, now);
        metrics.attempt(attempt.getChannel(), "TIMED_OUT", Duration.between(attempt.getCreatedAt(), now));
        return workflow.advanceStep(n, now, "confirmation timeout after " + attempt.getChannel()
                + " acceptance", "CONFIRMATION_TIMEOUT");
    }

    private void complete(PreparedSend prepared, SendResult result) {
        txTemplate.executeWithoutResult(status -> {
            SendCommand command = prepared.command();
            Notification n = notificationRepository.findByIdForUpdate(command.notificationId()).orElse(null);
            if (n == null) {
                return;
            }
            Instant now = clock.instant();
            if (!prepared.leaseToken().equals(n.getLockedBy())) {
                log.warn("Discarding provider outcome for notification id={} attempt id={}: lease was lost",
                        command.notificationId(), command.attemptId());
                // If the attempt was already recovered by another worker it is no longer SENDING and
                // is left untouched. Otherwise (for example a late receipt terminated the
                // notification while this send was in flight) close the dangling attempt.
                NotificationAttempt stale = attemptRepository.findByIdForUpdate(command.attemptId()).orElse(null);
                if (stale != null && stale.getStatus() == AttemptStatus.SENDING) {
                    stale.setStatus(AttemptStatus.FAILED);
                    stale.setProviderMessageId(result.providerMessageId());
                    stale.setErrorCode("LEASE_LOST");
                    stale.setErrorMessage("Provider outcome was discarded because the worker lease was no longer owned");
                    stale.setCompletedAt(now);
                    stale.setUpdatedAt(now);
                    attemptRepository.update(stale);
                    eventRepository.insert(n.getId(), EventType.ATTEMPT_FAILED, stale.getStepIndex(), stale.getId(),
                            stale.getChannel(), "Attempt closed without changing notification: worker lease was lost",
                            now);
                }
                metrics.leaseLost();
                return;
            }
            NotificationAttempt attempt = attemptRepository.findByIdForUpdate(command.attemptId()).orElse(null);
            if (attempt == null || attempt.getStatus() != AttemptStatus.SENDING) {
                log.error("Notification id={} has no SENDING attempt id={} while completing; re-queueing",
                        command.notificationId(), command.attemptId());
                n.releaseLease();
                n.setNextRunAt(now.plusSeconds(5));
                n.setUpdatedAt(now);
                notificationRepository.update(n);
                return;
            }

            ResolvedStep step = n.currentStep();
            Duration sendDuration = Duration.between(prepared.preparedAt(), now);
            attempt.setProviderMessageId(result.providerMessageId());
            attempt.setUpdatedAt(now);

            switch (result.outcome()) {
                case DELIVERED -> {
                    workflow.recordDelivered(n, attempt, now);
                    attemptRepository.update(attempt);
                    notificationRepository.update(n);
                    metrics.attempt(attempt.getChannel(), "DELIVERED", sendDuration);
                }
                case ACCEPTED -> {
                    Instant deadline = now.plusSeconds(step.confirmationTimeoutSeconds());
                    attempt.setStatus(AttemptStatus.ACCEPTED);
                    attempt.setAcceptedAt(now);
                    attempt.setConfirmationDeadline(deadline);
                    attempt.setCompletedAt(null);
                    attempt.setErrorCode(null);
                    attempt.setErrorMessage(null);
                    attemptRepository.update(attempt);

                    Instant wakeAt = n.getExpiresAt() != null && n.getExpiresAt().isBefore(deadline)
                            ? n.getExpiresAt() : deadline;
                    n.setStatus(NotificationStatus.AWAITING_RECEIPT);
                    n.setNextRunAt(wakeAt);
                    n.setUpdatedAt(now);
                    n.releaseLease();
                    notificationRepository.update(n);
                    eventRepository.insert(n.getId(), EventType.ATTEMPT_ACCEPTED, attempt.getStepIndex(),
                            attempt.getId(), attempt.getChannel(), "Accepted by " + attempt.getChannel()
                                    + " provider; awaiting delivery receipt by " + deadline, now);
                    metrics.attempt(attempt.getChannel(), "ACCEPTED", sendDuration);
                }
                case RETRYABLE_FAILURE, RATE_LIMITED -> {
                    boolean rateLimited = result.outcome() == SendOutcome.RATE_LIMITED;
                    String errorCode = TextUtils.hasText(result.errorCode()) ? result.errorCode()
                            : (rateLimited ? "PROVIDER_RATE_LIMITED" : "PROVIDER_RETRYABLE_ERROR");
                    String errorMessage = TextUtils.truncate(
                            TextUtils.hasText(result.errorMessage()) ? result.errorMessage()
                                    : "Provider reported a temporary failure", 900);
                    attempt.setStatus(AttemptStatus.FAILED);
                    attempt.setErrorCode(errorCode);
                    attempt.setErrorMessage(errorMessage);
                    attempt.setCompletedAt(now);
                    attemptRepository.update(attempt);
                    eventRepository.insert(n.getId(), EventType.ATTEMPT_FAILED, attempt.getStepIndex(),
                            attempt.getId(), attempt.getChannel(), "Attempt " + attempt.getAttemptNumber()
                                    + " via " + attempt.getChannel() + " failed: " + errorCode + " - " + errorMessage, now);
                    metrics.attempt(attempt.getChannel(), result.outcome().name(), sendDuration);

                    Instant retryAt = null;
                    if (attempt.getAttemptNumber() < step.maxAttempts()) {
                        Duration delay = rateLimited && result.retryAfter() != null && !result.retryAfter().isNegative()
                                ? result.retryAfter()
                                : Duration.ofSeconds(step.retryDelaySecondsAfter(attempt.getAttemptNumber()));
                        Instant candidate = now.plus(delay);
                        if (n.getExpiresAt() == null || candidate.isBefore(n.getExpiresAt())) {
                            retryAt = candidate;
                        }
                    }

                    if (retryAt != null) {
                        n.setStatus(NotificationStatus.QUEUED);
                        n.setNextRunAt(retryAt);
                        n.setUpdatedAt(now);
                        n.releaseLease();
                        notificationRepository.update(n);
                        eventRepository.insert(n.getId(), EventType.RETRY_SCHEDULED, attempt.getStepIndex(),
                                attempt.getId(), attempt.getChannel(), "Retry " + (attempt.getAttemptNumber() + 1)
                                        + "/" + step.maxAttempts() + " via " + attempt.getChannel()
                                        + " scheduled at " + retryAt + " after " + errorCode, now);
                        metrics.retry(attempt.getChannel(), rateLimited ? "RATE_LIMITED" : "RETRYABLE_FAILURE");
                    } else {
                        String category = rateLimited ? "RATE_LIMITED" : "RETRYABLE_FAILURE";
                        workflow.advanceStep(n, now, errorCode + " (" + errorMessage + ")", category);
                        n.releaseLease();
                        n.setUpdatedAt(now);
                        notificationRepository.update(n);
                    }
                }
                case PERMANENT_FAILURE -> {
                    String errorCode = TextUtils.hasText(result.errorCode()) ? result.errorCode()
                            : "PROVIDER_PERMANENT_FAILURE";
                    String errorMessage = TextUtils.truncate(
                            TextUtils.hasText(result.errorMessage()) ? result.errorMessage()
                                    : "Provider permanently rejected the message", 900);
                    attempt.setStatus(AttemptStatus.FAILED);
                    attempt.setErrorCode(errorCode);
                    attempt.setErrorMessage(errorMessage);
                    attempt.setCompletedAt(now);
                    attemptRepository.update(attempt);
                    eventRepository.insert(n.getId(), EventType.ATTEMPT_FAILED, attempt.getStepIndex(),
                            attempt.getId(), attempt.getChannel(), "Attempt " + attempt.getAttemptNumber()
                                    + " via " + attempt.getChannel() + " failed permanently: " + errorCode
                                    + " - " + errorMessage, now);
                    metrics.attempt(attempt.getChannel(), "PERMANENT_FAILURE", sendDuration);
                    workflow.advanceStep(n, now, errorCode + " (" + errorMessage + ")", "PERMANENT_FAILURE");
                    n.releaseLease();
                    n.setUpdatedAt(now);
                    notificationRepository.update(n);
                }
            }
        });
    }

    private void releaseAfterUnexpectedFailure(String notificationId, String leaseToken) {
        try {
            txTemplate.executeWithoutResult(status -> {
                Notification n = notificationRepository.findByIdForUpdate(notificationId).orElse(null);
                if (n == null || !leaseToken.equals(n.getLockedBy()) || n.getStatus().isTerminal()) {
                    return;
                }
                Instant now = clock.instant();
                n.releaseLease();
                n.setNextRunAt(now.plusSeconds(5));
                n.setUpdatedAt(now);
                notificationRepository.update(n);
            });
        } catch (RuntimeException ex) {
            log.error("Failed to release lease for notification id={}", notificationId, ex);
        }
    }

    private static String providerIdempotencyKey(String notificationId, int stepIndex, int attemptNumber) {
        return notificationId + ":s" + stepIndex + ":a" + attemptNumber;
    }

    private static String skipDescription(String reason) {
        return switch (reason) {
            case Recipient.OPTED_OUT -> "recipient opted out of this channel";
            case Recipient.NO_DESTINATION -> "recipient has no destination for this channel";
            default -> "channel is unavailable";
        };
    }

    private record PreparedSend(SendCommand command, String leaseToken, Instant preparedAt) {
    }
}
