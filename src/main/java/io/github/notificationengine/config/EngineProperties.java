package io.github.notificationengine.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "notifications")
public record EngineProperties(
        @DefaultValue Worker worker,
        @DefaultValue CircuitBreaker circuitBreaker,
        @DefaultValue DemoData demoData
) {
    public record Worker(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("500") long pollIntervalMs,
            @DefaultValue("25") int batchSize,
            @DefaultValue("30s") Duration leaseDuration
    ) {
    }

    public record CircuitBreaker(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("5") int failureThreshold,
            @DefaultValue("30s") Duration openDuration,
            @DefaultValue("1") int halfOpenMaxCalls
    ) {
    }

    public record DemoData(
            @DefaultValue("true") boolean enabled
    ) {
    }
}
