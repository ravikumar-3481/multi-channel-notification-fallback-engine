package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.Recipient;

import java.time.Instant;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.Set;

public record RecipientResponse(
        String id,
        String name,
        String email,
        String phone,
        String pushToken,
        String timezone,
        String locale,
        LocalTime quietHoursStart,
        LocalTime quietHoursEnd,
        Set<Channel> optedOutChannels,
        Instant createdAt,
        Instant updatedAt
) {
    public static RecipientResponse from(Recipient r) {
        Set<Channel> optedOut = EnumSet.noneOf(Channel.class);
        for (Channel channel : Channel.values()) {
            if (r.isOptedOut(channel)) {
                optedOut.add(channel);
            }
        }
        return new RecipientResponse(r.id(), r.name(), r.email(), r.phone(), r.pushToken(), r.timezone(),
                r.locale(), r.quietHoursStart(), r.quietHoursEnd(), optedOut, r.createdAt(), r.updatedAt());
    }
}
