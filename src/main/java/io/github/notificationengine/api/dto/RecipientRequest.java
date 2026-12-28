package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.Channel;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalTime;
import java.util.Set;

public record RecipientRequest(
        @NotBlank @Size(max = 200) String name,
        @Email @Size(max = 320) String email,
        @Size(max = 32) String phone,
        @Size(max = 512) String pushToken,
        @Size(max = 64) String timezone,
        @Size(max = 16) String locale,
        LocalTime quietHoursStart,
        LocalTime quietHoursEnd,
        Set<Channel> optedOutChannels
) {
}
