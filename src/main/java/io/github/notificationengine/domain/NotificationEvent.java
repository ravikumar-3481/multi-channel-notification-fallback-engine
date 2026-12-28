package io.github.notificationengine.domain;

import java.time.Instant;

public record NotificationEvent(
        Long id,
        String notificationId,
        EventType eventType,
        Integer stepIndex,
        String attemptId,
        Channel channel,
        String message,
        Instant occurredAt
) {
}
