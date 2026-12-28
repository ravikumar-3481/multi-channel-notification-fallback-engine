package io.github.notificationengine.domain;

import java.time.Instant;
import java.util.List;

/**
 * Aggregate root for one logical notification. Identity, request metadata and the resolved
 * plan are immutable; workflow state is mutated by the processor while holding the row lock.
 */
public final class Notification {

    private final String id;
    private final String idempotencyKey;
    private final String requestHash;
    private final String recipientId;
    private final String templateKey;
    private final String policyKey;
    private final int policyVersion;
    private final Priority priority;
    private final List<ResolvedStep> plan;
    private final Instant createdAt;
    private final Instant expiresAt;

    private NotificationStatus status;
    private int currentStepIndex;
    private int attemptsOnCurrentStep;
    private Instant nextRunAt;
    private Instant updatedAt;
    private Instant completedAt;
    private String lockedBy;
    private Instant lockedUntil;
    private Channel winningChannel;
    private String winningAttemptId;
    private String failureCode;
    private String failureMessage;

    public Notification(
            String id,
            String idempotencyKey,
            String requestHash,
            String recipientId,
            String templateKey,
            String policyKey,
            int policyVersion,
            Priority priority,
            NotificationStatus status,
            List<ResolvedStep> plan,
            int currentStepIndex,
            int attemptsOnCurrentStep,
            Instant nextRunAt,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            String lockedBy,
            Instant lockedUntil,
            Channel winningChannel,
            String winningAttemptId,
            String failureCode,
            String failureMessage
    ) {
        this.id = id;
        this.idempotencyKey = idempotencyKey;
        this.requestHash = requestHash;
        this.recipientId = recipientId;
        this.templateKey = templateKey;
        this.policyKey = policyKey;
        this.policyVersion = policyVersion;
        this.priority = priority;
        this.status = status;
        this.plan = List.copyOf(plan);
        this.currentStepIndex = currentStepIndex;
        this.attemptsOnCurrentStep = attemptsOnCurrentStep;
        this.nextRunAt = nextRunAt;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.completedAt = completedAt;
        this.lockedBy = lockedBy;
        this.lockedUntil = lockedUntil;
        this.winningChannel = winningChannel;
        this.winningAttemptId = winningAttemptId;
        this.failureCode = failureCode;
        this.failureMessage = failureMessage;
    }

    public String getId() { return id; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public String getRecipientId() { return recipientId; }
    public String getTemplateKey() { return templateKey; }
    public String getPolicyKey() { return policyKey; }
    public int getPolicyVersion() { return policyVersion; }
    public Priority getPriority() { return priority; }
    public List<ResolvedStep> getPlan() { return plan; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }

    public NotificationStatus getStatus() { return status; }
    public void setStatus(NotificationStatus status) { this.status = status; }
    public int getCurrentStepIndex() { return currentStepIndex; }
    public void setCurrentStepIndex(int currentStepIndex) { this.currentStepIndex = currentStepIndex; }
    public int getAttemptsOnCurrentStep() { return attemptsOnCurrentStep; }
    public void setAttemptsOnCurrentStep(int attemptsOnCurrentStep) { this.attemptsOnCurrentStep = attemptsOnCurrentStep; }
    public Instant getNextRunAt() { return nextRunAt; }
    public void setNextRunAt(Instant nextRunAt) { this.nextRunAt = nextRunAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
    public String getLockedBy() { return lockedBy; }
    public void setLockedBy(String lockedBy) { this.lockedBy = lockedBy; }
    public Instant getLockedUntil() { return lockedUntil; }
    public void setLockedUntil(Instant lockedUntil) { this.lockedUntil = lockedUntil; }
    public Channel getWinningChannel() { return winningChannel; }
    public void setWinningChannel(Channel winningChannel) { this.winningChannel = winningChannel; }
    public String getWinningAttemptId() { return winningAttemptId; }
    public void setWinningAttemptId(String winningAttemptId) { this.winningAttemptId = winningAttemptId; }
    public String getFailureCode() { return failureCode; }
    public void setFailureCode(String failureCode) { this.failureCode = failureCode; }
    public String getFailureMessage() { return failureMessage; }
    public void setFailureMessage(String failureMessage) { this.failureMessage = failureMessage; }

    public ResolvedStep currentStep() {
        return plan.get(currentStepIndex);
    }

    public boolean hasCurrentStep() {
        return currentStepIndex >= 0 && currentStepIndex < plan.size();
    }

    /** Clears any worker lease. Callers must hold the row lock. */
    public void releaseLease() {
        this.lockedBy = null;
        this.lockedUntil = null;
    }

    public void succeed(Channel channel, String attemptId, Instant now) {
        this.status = NotificationStatus.SUCCEEDED;
        this.winningChannel = channel;
        this.winningAttemptId = attemptId;
        this.completedAt = now;
        this.nextRunAt = now;
        this.failureCode = null;
        this.failureMessage = null;
        this.releaseLease();
    }

    public void fail(String code, String message, Instant now) {
        this.status = NotificationStatus.FAILED;
        this.failureCode = code;
        this.failureMessage = message;
        this.completedAt = now;
        this.nextRunAt = now;
        this.releaseLease();
    }

    public void markTerminal(NotificationStatus terminalStatus, String code, String message, Instant now) {
        this.status = terminalStatus;
        this.failureCode = code;
        this.failureMessage = message;
        this.completedAt = now;
        this.nextRunAt = now;
        this.releaseLease();
    }
}
