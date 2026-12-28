package io.github.notificationengine.domain;

public enum SendOutcome {
    /** Synchronously confirmed delivered. */
    DELIVERED,
    /** Accepted by the provider; delivery confirmation will arrive asynchronously. */
    ACCEPTED,
    /** Temporary provider error, safe to retry on the same channel. */
    RETRYABLE_FAILURE,
    /** Permanent rejection; retrying the same channel is pointless. */
    PERMANENT_FAILURE,
    /** Provider rate limited the request; may carry a retry-after hint. */
    RATE_LIMITED
}
