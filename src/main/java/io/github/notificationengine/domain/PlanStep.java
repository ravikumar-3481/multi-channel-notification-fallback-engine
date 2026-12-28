package io.github.notificationengine.domain;

/**
 * One step of a fallback policy. A step is retried up to {@code maxAttempts} times on
 * retryable failures before the engine moves to the next step.
 */
public record PlanStep(
        Channel channel,
        int maxAttempts,
        int retryDelaySeconds,
        double backoffMultiplier,
        int confirmationTimeoutSeconds
) {
    public PlanStep {
        if (channel == null) {
            throw new IllegalArgumentException("channel is required");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (retryDelaySeconds < 0) {
            throw new IllegalArgumentException("retryDelaySeconds must be >= 0");
        }
        if (backoffMultiplier < 1.0d) {
            throw new IllegalArgumentException("backoffMultiplier must be >= 1");
        }
        if (confirmationTimeoutSeconds < 1) {
            throw new IllegalArgumentException("confirmationTimeoutSeconds must be >= 1");
        }
    }

    /**
     * Exponential backoff: delay = base * multiplier^(attemptNumber - 1), capped at one hour.
     */
    public long retryDelaySecondsAfter(int attemptNumber) {
        double delay = retryDelaySeconds * Math.pow(backoffMultiplier, Math.max(0, attemptNumber - 1));
        return (long) Math.min(3600d, Math.round(delay));
    }
}
