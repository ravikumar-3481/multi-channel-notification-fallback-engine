package io.github.notificationengine.domain;

public enum NotificationStatus {
    /** Ready to be evaluated by a worker at {@code nextRunAt}. */
    QUEUED,
    /** Provider accepted a send; awaiting an asynchronous delivery receipt or timeout. */
    AWAITING_RECEIPT,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    /** No channel in the plan was usable (missing destination or recipient opted out). */
    SUPPRESSED;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == SUPPRESSED;
    }

    public boolean isActive() {
        return !isTerminal();
    }
}
