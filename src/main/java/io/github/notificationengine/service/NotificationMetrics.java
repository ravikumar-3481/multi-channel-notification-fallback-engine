package io.github.notificationengine.service;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.NotificationStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Central place for business metrics exposed through Micrometer / Prometheus.
 */
@Component
public class NotificationMetrics {

    private final MeterRegistry registry;

    public NotificationMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void notificationCreated(String policyKey, NotificationStatus status) {
        // Named ".intake" rather than ".created": Micrometer's Prometheus naming convention strips
        // the "created" suffix before appending "_total", which would collapse the metric to
        // "notifications_total".
        registry.counter("notifications.intake",
                "policy", policyKey,
                "status", status.name()).increment();
    }

    public void notificationCompleted(NotificationStatus status, Channel channel, String failureCode) {
        registry.counter("notifications.completed",
                "status", status.name(),
                "channel", channel == null ? "none" : channel.name(),
                "failure_code", failureCode == null ? "none" : failureCode).increment();
    }

    public void attempt(Channel channel, String outcome, Duration duration) {
        registry.counter("notifications.attempts",
                "channel", channel.name(),
                "outcome", outcome).increment();
        Duration safeDuration = duration == null || duration.isNegative() ? Duration.ZERO : duration;
        registry.timer("notifications.attempt.duration",
                "channel", channel.name(),
                "outcome", outcome).record(safeDuration);
    }

    public void retry(Channel channel, String reason) {
        registry.counter("notifications.retries",
                "channel", channel.name(),
                "reason", reason).increment();
    }

    public void fallback(Channel from, Channel to, String reason) {
        registry.counter("notifications.fallbacks",
                "from", from == null ? "none" : from.name(),
                "to", to == null ? "none" : to.name(),
                "reason", reason).increment();
    }

    public void skipped(Channel channel, String reason) {
        registry.counter("notifications.skipped_steps",
                "channel", channel.name(),
                "reason", reason).increment();
    }

    public void leaseLost() {
        registry.counter("notifications.lease_lost").increment();
    }

    public void processingError() {
        registry.counter("notifications.processing_errors").increment();
    }

    public void receipt(Channel channel, String receiptStatus, boolean applied) {
        registry.counter("notifications.receipts",
                "channel", channel.name(),
                "receipt_status", receiptStatus,
                "applied", Boolean.toString(applied)).increment();
    }
}
