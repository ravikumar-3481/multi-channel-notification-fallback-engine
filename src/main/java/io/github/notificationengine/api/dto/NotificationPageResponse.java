package io.github.notificationengine.api.dto;

import java.util.List;

public record NotificationPageResponse(
        List<NotificationSummaryResponse> items,
        long total,
        int limit,
        int offset
) {
}
