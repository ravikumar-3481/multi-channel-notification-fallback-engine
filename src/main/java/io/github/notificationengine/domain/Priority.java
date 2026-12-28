package io.github.notificationengine.domain;

public enum Priority {
    CRITICAL,
    HIGH,
    NORMAL,
    LOW;

    /**
     * Only critical notifications (for example OTPs and security alerts) are allowed
     * to bypass a recipient's quiet hours.
     */
    public boolean bypassesQuietHours() {
        return this == CRITICAL;
    }
}
