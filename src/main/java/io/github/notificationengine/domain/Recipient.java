package io.github.notificationengine.domain;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Optional;

public record Recipient(
        String id,
        String name,
        String email,
        boolean emailOptedOut,
        String phone,
        boolean smsOptedOut,
        String pushToken,
        boolean pushOptedOut,
        String timezone,
        String locale,
        LocalTime quietHoursStart,
        LocalTime quietHoursEnd,
        Instant createdAt,
        Instant updatedAt
) {
    public static final String NO_DESTINATION = "NO_DESTINATION";
    public static final String OPTED_OUT = "OPTED_OUT";

    public ZoneId zone() {
        return ZoneId.of(timezone);
    }

    public String destination(Channel channel) {
        return switch (channel) {
            case EMAIL -> email;
            case SMS -> phone;
            case PUSH -> pushToken;
        };
    }

    public boolean isOptedOut(Channel channel) {
        return switch (channel) {
            case EMAIL -> emailOptedOut;
            case SMS -> smsOptedOut;
            case PUSH -> pushOptedOut;
        };
    }

    /**
     * Returns the reason this recipient cannot be reached on a channel, or empty when eligible.
     * Missing destination takes precedence: a channel without a destination cannot be used even
     * if it was never explicitly opted out.
     */
    public Optional<String> ineligibilityReason(Channel channel) {
        String destination = destination(channel);
        if (destination == null || destination.isBlank()) {
            return Optional.of(NO_DESTINATION);
        }
        if (isOptedOut(channel)) {
            return Optional.of(OPTED_OUT);
        }
        return Optional.empty();
    }

    public boolean isEligible(Channel channel) {
        return ineligibilityReason(channel).isEmpty();
    }

    public boolean hasQuietHours() {
        return quietHoursStart != null && quietHoursEnd != null && !quietHoursStart.equals(quietHoursEnd);
    }
}
