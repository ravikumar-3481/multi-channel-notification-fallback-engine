package io.github.notificationengine.api.dto;

import io.github.notificationengine.domain.ReceiptStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record ReceiptRequest(
        @NotBlank @Size(max = 200) String providerMessageId,
        @NotNull ReceiptStatus status,
        @Size(max = 64) String errorCode,
        @Size(max = 1000) String errorMessage
) {
}
