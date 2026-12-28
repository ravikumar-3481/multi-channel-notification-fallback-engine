package io.github.notificationengine.domain;

import java.time.Instant;
import java.util.Map;

public record NotificationTemplate(
        String templateKey,
        String name,
        String description,
        String defaultPolicyKey,
        Priority defaultPriority,
        Integer expirySeconds,
        Map<Channel, TemplateVariant> variants,
        Instant createdAt,
        Instant updatedAt
) {
    public NotificationTemplate {
        variants = Map.copyOf(variants);
    }
}
