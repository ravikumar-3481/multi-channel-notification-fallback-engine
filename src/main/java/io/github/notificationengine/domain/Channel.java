package io.github.notificationengine.domain;

import java.util.Locale;

public enum Channel {
    EMAIL,
    SMS,
    PUSH;

    public static Channel parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Channel is required");
        }
        try {
            return Channel.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported channel: " + value);
        }
    }
}
