package io.github.notificationengine.util;

import io.github.notificationengine.domain.Channel;

/**
 * Masks destinations before they are persisted on attempts, so audit and API responses never
 * expose full contact details.
 */
public final class DestinationMasker {

    private DestinationMasker() {
    }

    public static String mask(Channel channel, String destination) {
        if (destination == null || destination.isBlank()) {
            return "***";
        }
        return switch (channel) {
            case EMAIL -> maskEmail(destination);
            case SMS, PUSH -> maskTail(destination);
        };
    }

    private static String maskEmail(String email) {
        int at = email.indexOf('@');
        if (at <= 0) {
            return maskTail(email);
        }
        String domain = email.substring(at + 1);
        return email.charAt(0) + "***@" + domain;
    }

    private static String maskTail(String value) {
        if (value.length() <= 4) {
            return "***";
        }
        return "***" + value.substring(value.length() - 4);
    }
}
