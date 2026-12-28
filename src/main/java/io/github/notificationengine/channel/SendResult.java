package io.github.notificationengine.channel;

import io.github.notificationengine.domain.SendOutcome;

import java.time.Duration;

public record SendResult(
        SendOutcome outcome,
        String providerMessageId,
        String errorCode,
        String errorMessage,
        Duration retryAfter
) {
    public static SendResult delivered(String providerMessageId) {
        return new SendResult(SendOutcome.DELIVERED, providerMessageId, null, null, null);
    }

    public static SendResult accepted(String providerMessageId) {
        return new SendResult(SendOutcome.ACCEPTED, providerMessageId, null, null, null);
    }

    public static SendResult permanentFailure(String errorCode, String errorMessage) {
        return new SendResult(SendOutcome.PERMANENT_FAILURE, null, errorCode, errorMessage, null);
    }

    public static SendResult retryableFailure(String errorCode, String errorMessage) {
        return new SendResult(SendOutcome.RETRYABLE_FAILURE, null, errorCode, errorMessage, null);
    }

    public static SendResult rateLimited(String errorCode, String errorMessage, Duration retryAfter) {
        return new SendResult(SendOutcome.RATE_LIMITED, null, errorCode, errorMessage, retryAfter);
    }

    public boolean isProviderFailure() {
        return outcome == SendOutcome.RETRYABLE_FAILURE || outcome == SendOutcome.RATE_LIMITED;
    }
}
