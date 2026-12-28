package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Channel;

/**
 * Public view of one snapshotted plan step. Rendered message bodies are deliberately omitted:
 * the snapshot stored on the notification can contain sensitive values (for example OTP codes)
 * and is never returned by the API or written to logs.
 */
public record PlanStepResponse(
        Channel channel,
        int maxAttempts,
        int retryDelaySeconds,
        double backoffMultiplier,
        int confirmationTimeoutSeconds
) {
}
