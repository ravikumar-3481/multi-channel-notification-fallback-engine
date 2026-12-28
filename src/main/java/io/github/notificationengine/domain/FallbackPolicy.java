package io.github.notificationengine.domain;

import java.time.Instant;
import java.util.List;

public record FallbackPolicy(
        String policyKey,
        int version,
        String name,
        String description,
        List<PlanStep> steps,
        Instant createdAt,
        Instant updatedAt
) {
    public FallbackPolicy {
        steps = List.copyOf(steps);
    }
}
