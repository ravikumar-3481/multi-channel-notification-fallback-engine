package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;

import java.time.Instant;

public record EventResponse(
        Long id,
        EventType type,
        Integer stepIndex,
        String attemptId,
        Channel channel,
        String message,
        Instant occurredAt
) {
}
