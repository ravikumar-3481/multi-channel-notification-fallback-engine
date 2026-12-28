package io.github.notificationengine.api;

import io.github.notificationengine.api.dto.RecipientRequest;
import io.github.notificationengine.api.dto.RecipientResponse;
import io.github.notificationengine.domain.Recipient;
import io.github.notificationengine.service.RecipientService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/recipients")
public class RecipientController {

    private final RecipientService recipientService;

    public RecipientController(RecipientService recipientService) {
        this.recipientService = recipientService;
    }

    @PutMapping("/{id}")
    public RecipientResponse upsert(@PathVariable String id, @Valid @RequestBody RecipientRequest request) {
        Recipient recipient = recipientService.upsert(id, new RecipientService.UpsertRecipient(
                request.name(), request.email(), request.phone(), request.pushToken(),
                request.timezone(), request.locale(), request.quietHoursStart(), request.quietHoursEnd(),
                request.optedOutChannels()));
        return RecipientResponse.from(recipient);
    }

    @GetMapping("/{id}")
    public RecipientResponse get(@PathVariable String id) {
        return RecipientResponse.from(recipientService.get(id));
    }

    @GetMapping
    public List<RecipientResponse> list() {
        return recipientService.list().stream().map(RecipientResponse::from).toList();
    }
}
