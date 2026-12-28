package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.Priority;

import java.time.Instant;
import java.util.List;

public record NotificationDetailResponse(
        String id,
        String recipientId,
        String templateKey,
        String policyKey,
        int policyVersion,
        Priority priority,
        NotificationStatus status,
        int currentStepIndex,
        int totalSteps,
        int attemptsOnCurrentStep,
        Instant nextRunAt,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt,
        Channel winningChannel,
        String winningAttemptId,
        String failureCode,
        String failureMessage,
        List<PlanStepResponse> plan,
        List<AttemptResponse> attempts,
        List<EventResponse> events
) {
}
