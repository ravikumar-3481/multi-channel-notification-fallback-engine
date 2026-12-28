package io.github.notificationengine.api;

import io.github.notificationengine.api.dto.CreateNotificationRequest;
import io.github.notificationengine.api.dto.NotificationDetailResponse;
import io.github.notificationengine.api.dto.NotificationPageResponse;
import io.github.notificationengine.api.dto.NotificationSummaryResponse;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.service.NotificationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService notificationService;
    private final NotificationApiMapper mapper;

    public NotificationController(NotificationService notificationService, NotificationApiMapper mapper) {
        this.notificationService = notificationService;
        this.mapper = mapper;
    }

    @PostMapping
    public ResponseEntity<NotificationSummaryResponse> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateNotificationRequest request
    ) {
        NotificationService.NotificationCreation creation = notificationService.create(
                new NotificationService.CreateNotificationCommand(
                        idempotencyKey,
                        request.recipientId(),
                        request.templateKey(),
                        request.variables(),
                        request.priority(),
                        request.policyKey(),
                        request.scheduledAt(),
                        request.expiresAt()
                ));
        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(creation.notification().getId())
                .toUri();
        return ResponseEntity.status(creation.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .location(location)
                .body(mapper.toSummary(creation.notification()));
    }

    @GetMapping("/{id}")
    public NotificationDetailResponse get(@PathVariable String id) {
        return mapper.toDetail(notificationService.getDetail(id));
    }

    @GetMapping
    public NotificationPageResponse list(
            @RequestParam(required = false) NotificationStatus status,
            @RequestParam(required = false) String recipientId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "0") int offset
    ) {
        NotificationService.NotificationPage page = notificationService.search(status, recipientId, limit, offset);
        return new NotificationPageResponse(mapper.toSummaries(page.items()), page.total(), page.limit(), page.offset());
    }

    @PostMapping("/{id}/cancel")
    public NotificationDetailResponse cancel(@PathVariable String id) {
        return mapper.toDetail(notificationService.cancel(id));
    }
}
