package io.github.notificationengine.domain;

public enum AttemptStatus {
    /** Attempt persisted and handed to the provider; outcome not recorded yet. */
    SENDING,
    /** Provider accepted the message and a delivery receipt is pending. */
    ACCEPTED,
    DELIVERED,
    /** Provider rejected the attempt, or a failure receipt was received. */
    FAILED,
    /** No delivery receipt arrived before the confirmation deadline or expiry. */
    TIMED_OUT,
    /** Channel was skipped because the recipient could not be reached on it. */
    SKIPPED
}
