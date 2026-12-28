package io.github.notificationengine.api;

import io.github.notificationengine.api.dto.AttemptResponse;
import io.github.notificationengine.api.dto.EventResponse;
import io.github.notificationengine.api.dto.NotificationDetailResponse;
import io.github.notificationengine.api.dto.NotificationSummaryResponse;
import io.github.notificationengine.api.dto.PlanStepResponse;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationEvent;
import io.github.notificationengine.domain.ResolvedStep;
import io.github.notificationengine.service.NotificationService;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class NotificationApiMapper {

    public NotificationSummaryResponse toSummary(Notification n) {
        return new NotificationSummaryResponse(
                n.getId(), n.getRecipientId(), n.getTemplateKey(), n.getPolicyKey(), n.getPolicyVersion(),
                n.getPriority(), n.getStatus(), n.getCurrentStepIndex(), n.getPlan().size(),
                n.getAttemptsOnCurrentStep(), n.getNextRunAt(), n.getExpiresAt(), n.getCreatedAt(),
                n.getUpdatedAt(), n.getCompletedAt(), n.getWinningChannel(), n.getWinningAttemptId(),
                n.getFailureCode(), n.getFailureMessage()
        );
    }

    public NotificationDetailResponse toDetail(NotificationService.NotificationDetail detail) {
        Notification n = detail.notification();
        return new NotificationDetailResponse(
                n.getId(), n.getRecipientId(), n.getTemplateKey(), n.getPolicyKey(), n.getPolicyVersion(),
                n.getPriority(), n.getStatus(), n.getCurrentStepIndex(), n.getPlan().size(),
                n.getAttemptsOnCurrentStep(), n.getNextRunAt(), n.getExpiresAt(), n.getCreatedAt(),
                n.getUpdatedAt(), n.getCompletedAt(), n.getWinningChannel(), n.getWinningAttemptId(),
                n.getFailureCode(), n.getFailureMessage(),
                n.getPlan().stream().map(this::toPlanStep).toList(),
                detail.attempts().stream().map(this::toAttempt).toList(),
                detail.events().stream().map(this::toEvent).toList()
        );
    }

    private PlanStepResponse toPlanStep(ResolvedStep step) {
        return new PlanStepResponse(step.channel(), step.maxAttempts(), step.retryDelaySeconds(),
                step.backoffMultiplier(), step.confirmationTimeoutSeconds());
    }

    private AttemptResponse toAttempt(NotificationAttempt a) {
        return new AttemptResponse(a.getId(), a.getStepIndex(), a.getAttemptNumber(), a.getChannel(),
                a.getDestinationMasked(), a.getStatus(), a.getProviderMessageId(), a.getErrorCode(),
                a.getErrorMessage(), a.getAcceptedAt(), a.getConfirmationDeadline(), a.getCompletedAt(),
                a.getCreatedAt());
    }

    private EventResponse toEvent(NotificationEvent e) {
        return new EventResponse(e.id(), e.eventType(), e.stepIndex(), e.attemptId(), e.channel(),
                e.message(), e.occurredAt());
    }

    public List<NotificationSummaryResponse> toSummaries(List<Notification> notifications) {
        return notifications.stream().map(this::toSummary).toList();
    }
}
