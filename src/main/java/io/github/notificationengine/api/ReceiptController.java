package io.github.notificationengine.api;

import io.github.notificationengine.api.dto.ReceiptRequest;
import io.github.notificationengine.api.dto.ReceiptResponse;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.service.ReceiptService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/receipts")
public class ReceiptController {

    private final ReceiptService receiptService;

    public ReceiptController(ReceiptService receiptService) {
        this.receiptService = receiptService;
    }

    @PostMapping("/{channel}")
    public ReceiptResponse receive(@PathVariable String channel, @Valid @RequestBody ReceiptRequest request) {
        Channel parsedChannel;
        try {
            parsedChannel = Channel.parse(channel);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_CHANNEL", ex.getMessage());
        }
        ReceiptService.ReceiptResult result = receiptService.handle(parsedChannel,
                new ReceiptService.ReceiptCommand(request.providerMessageId(), request.status(),
                        request.errorCode(), request.errorMessage()));
        return new ReceiptResponse(
                request.providerMessageId(),
                parsedChannel,
                request.status(),
                result.attempt().getStatus().name(),
                result.notification().getId(),
                result.notification().getStatus().name(),
                result.applied(),
                result.notificationChanged(),
                result.reason()
        );
    }
}
