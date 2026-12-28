package io.github.notificationengine.domain;

import java.time.Instant;

/**
 * One delivery attempt (or one skip record) for a notification step.
 */
public final class NotificationAttempt {

    private final String id;
    private final String notificationId;
    private final int stepIndex;
    private final int attemptNumber;
    private final Channel channel;
    private final String destinationMasked;
    private final String idempotencyKey;
    private final Instant createdAt;

    private String providerMessageId;
    private AttemptStatus status;
    private String errorCode;
    private String errorMessage;
    private Instant acceptedAt;
    private Instant confirmationDeadline;
    private Instant completedAt;
    private Instant updatedAt;

    public NotificationAttempt(
            String id,
            String notificationId,
            int stepIndex,
            int attemptNumber,
            Channel channel,
            String destinationMasked,
            String idempotencyKey,
            String providerMessageId,
            AttemptStatus status,
            String errorCode,
            String errorMessage,
            Instant acceptedAt,
            Instant confirmationDeadline,
            Instant completedAt,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = id;
        this.notificationId = notificationId;
        this.stepIndex = stepIndex;
        this.attemptNumber = attemptNumber;
        this.channel = channel;
        this.destinationMasked = destinationMasked;
        this.idempotencyKey = idempotencyKey;
        this.providerMessageId = providerMessageId;
        this.status = status;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.acceptedAt = acceptedAt;
        this.confirmationDeadline = confirmationDeadline;
        this.completedAt = completedAt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public String getId() { return id; }
    public String getNotificationId() { return notificationId; }
    public int getStepIndex() { return stepIndex; }
    public int getAttemptNumber() { return attemptNumber; }
    public Channel getChannel() { return channel; }
    public String getDestinationMasked() { return destinationMasked; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public Instant getCreatedAt() { return createdAt; }

    public String getProviderMessageId() { return providerMessageId; }
    public void setProviderMessageId(String providerMessageId) { this.providerMessageId = providerMessageId; }
    public AttemptStatus getStatus() { return status; }
    public void setStatus(AttemptStatus status) { this.status = status; }
    public String getErrorCode() { return errorCode; }
    public void setErrorCode(String errorCode) { this.errorCode = errorCode; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public Instant getAcceptedAt() { return acceptedAt; }
    public void setAcceptedAt(Instant acceptedAt) { this.acceptedAt = acceptedAt; }
    public Instant getConfirmationDeadline() { return confirmationDeadline; }
    public void setConfirmationDeadline(Instant confirmationDeadline) { this.confirmationDeadline = confirmationDeadline; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
