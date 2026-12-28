package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.ReceiptStatus;

public record ReceiptResponse(
        String providerMessageId,
        Channel channel,
        ReceiptStatus receiptStatus,
        String attemptStatus,
        String notificationId,
        String notificationStatus,
        boolean applied,
        boolean notificationChanged,
        String reason
) {
}
