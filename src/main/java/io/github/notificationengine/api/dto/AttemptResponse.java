package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;

import java.time.Instant;

public record AttemptResponse(
        String id,
        int stepIndex,
        int attemptNumber,
        Channel channel,
        String destinationMasked,
        AttemptStatus status,
        String providerMessageId,
        String errorCode,
        String errorMessage,
        Instant acceptedAt,
        Instant confirmationDeadline,
        Instant completedAt,
        Instant createdAt
) {
}
