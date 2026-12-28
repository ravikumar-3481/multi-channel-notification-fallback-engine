package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Priority;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Map;

public record CreateNotificationRequest(
        @NotBlank @Size(max = 64) String recipientId,
        @NotBlank @Size(max = 64) String templateKey,
        @Size(max = 100) Map<String, @Size(max = 4000) String> variables,
        Priority priority,
        @Size(max = 64) String policyKey,
        Instant scheduledAt,
        Instant expiresAt
) {
}
