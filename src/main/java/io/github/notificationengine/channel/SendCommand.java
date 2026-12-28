package io.github.notificationengine.channel;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.MessageContent;

/**
 * Everything a channel adapter needs to deliver one attempt. The idempotency key is stable for
 * a given (notification, step, attempt) and should be forwarded to providers that support it.
 */
public record SendCommand(
        String notificationId,
        String attemptId,
        String idempotencyKey,
        int stepIndex,
        int attemptNumber,
        String recipientId,
        Channel channel,
        String destination,
        MessageContent content
) {
}
