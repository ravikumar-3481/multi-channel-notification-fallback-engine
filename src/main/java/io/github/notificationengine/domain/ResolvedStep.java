package io.github.notificationengine.domain;

/**
 * A policy step with rendered message content, snapshotted onto a notification at intake.
 * In-flight notifications are therefore unaffected by later catalog changes.
 */
public record ResolvedStep(
        Channel channel,
        int maxAttempts,
        int retryDelaySeconds,
        double backoffMultiplier,
        int confirmationTimeoutSeconds,
        MessageContent content
) {
    public static ResolvedStep from(PlanStep step, MessageContent content) {
        return new ResolvedStep(
                step.channel(),
                step.maxAttempts(),
                step.retryDelaySeconds(),
                step.backoffMultiplier(),
                step.confirmationTimeoutSeconds(),
                content
        );
    }

    public PlanStep asPlanStep() {
        return new PlanStep(channel, maxAttempts, retryDelaySeconds, backoffMultiplier, confirmationTimeoutSeconds);
    }

    public long retryDelaySecondsAfter(int attemptNumber) {
        return asPlanStep().retryDelaySecondsAfter(attemptNumber);
    }
}
