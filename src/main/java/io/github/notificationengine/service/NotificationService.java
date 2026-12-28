package io.github.notificationengine.service;

import io.github.notificationengine.api.ApiException;
import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.FallbackPolicy;
import io.github.notificationengine.domain.MessageContent;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationEvent;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.NotificationTemplate;
import io.github.notificationengine.domain.PlanStep;
import io.github.notificationengine.domain.Priority;
import io.github.notificationengine.domain.Recipient;
import io.github.notificationengine.domain.ResolvedStep;
import io.github.notificationengine.domain.TemplateVariant;
import io.github.notificationengine.repository.AttemptRepository;
import io.github.notificationengine.repository.EventRepository;
import io.github.notificationengine.repository.NotificationRepository;
import io.github.notificationengine.repository.PolicyRepository;
import io.github.notificationengine.repository.TemplateRepository;
import io.github.notificationengine.util.TextUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class NotificationService {

    private final NotificationRepository notificationRepository;
    private final AttemptRepository attemptRepository;
    private final EventRepository eventRepository;
    private final PolicyRepository policyRepository;
    private final TemplateRepository templateRepository;
    private final RecipientService recipientService;
    private final TemplateRenderer templateRenderer;
    private final IdempotencyHasher idempotencyHasher;
    private final NotificationMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public NotificationService(
            NotificationRepository notificationRepository,
            AttemptRepository attemptRepository,
            EventRepository eventRepository,
            PolicyRepository policyRepository,
            TemplateRepository templateRepository,
            RecipientService recipientService,
            TemplateRenderer templateRenderer,
            IdempotencyHasher idempotencyHasher,
            NotificationMetrics metrics,
            Clock clock,
            TransactionTemplate txTemplate
    ) {
        this.notificationRepository = notificationRepository;
        this.attemptRepository = attemptRepository;
        this.eventRepository = eventRepository;
        this.policyRepository = policyRepository;
        this.templateRepository = templateRepository;
        this.recipientService = recipientService;
        this.templateRenderer = templateRenderer;
        this.idempotencyHasher = idempotencyHasher;
        this.metrics = metrics;
        this.clock = clock;
        this.txTemplate = txTemplate;
    }

    public record CreateNotificationCommand(
            String idempotencyKey,
            String recipientId,
            String templateKey,
            Map<String, String> variables,
            Priority priority,
            String policyKey,
            Instant scheduledAt,
            Instant expiresAt
    ) {
    }

    public record NotificationCreation(Notification notification, boolean created) {
    }

    public record NotificationDetail(
            Notification notification,
            List<NotificationAttempt> attempts,
            List<NotificationEvent> events
    ) {
    }

    public record NotificationPage(List<Notification> items, long total, int limit, int offset) {
    }

    public NotificationCreation create(CreateNotificationCommand command) {
        if (!TextUtils.hasText(command.idempotencyKey()) || command.idempotencyKey().length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key header is required and must be at most 200 characters");
        }
        if (!TextUtils.hasText(command.recipientId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "recipientId is required");
        }
        if (!TextUtils.hasText(command.templateKey())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "templateKey is required");
        }
        Map<String, String> variables = command.variables() == null ? Map.of() : command.variables();
        String requestHash = idempotencyHasher.hash(new IdempotencyHasher.Fingerprint(
                command.recipientId().trim(),
                command.templateKey().trim(),
                TextUtils.hasText(command.policyKey()) ? command.policyKey().trim() : null,
                command.priority(),
                variables,
                command.scheduledAt(),
                command.expiresAt()
        ));

        Notification existing = notificationRepository.findByIdempotencyKey(command.idempotencyKey()).orElse(null);
        if (existing != null) {
            return replay(existing, requestHash);
        }

        Instant now = clock.instant();
        Recipient recipient = recipientService.get(command.recipientId().trim());
        NotificationTemplate template = templateRepository.findByKey(command.templateKey().trim())
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TEMPLATE_NOT_FOUND",
                        "Unknown template: " + command.templateKey()));
        String policyKey = TextUtils.hasText(command.policyKey())
                ? command.policyKey().trim() : template.defaultPolicyKey();
        FallbackPolicy policy = policyRepository.findByKey(policyKey)
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "POLICY_NOT_FOUND",
                        "Unknown fallback policy: " + policyKey));

        Priority priority = command.priority() == null ? template.defaultPriority() : command.priority();
        if (priority.ordinal() < template.defaultPriority().ordinal()) {
            // Prevent clients from escalating a low-priority template (for example a marketing
            // digest) to CRITICAL just to bypass quiet hours or alter provider treatment.
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "PRIORITY_ESCALATION_NOT_ALLOWED",
                    "Requested priority " + priority + " exceeds template default "
                            + template.defaultPriority() + " for template " + template.templateKey());
        }

        Instant firstRunAt = command.scheduledAt() != null && command.scheduledAt().isAfter(now)
                ? command.scheduledAt() : now;
        Instant expiresAt;
        if (command.expiresAt() != null) {
            if (!command.expiresAt().isAfter(now)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EXPIRY", "expiresAt must be in the future");
            }
            if (!command.expiresAt().isAfter(firstRunAt)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EXPIRY",
                        "expiresAt must be after scheduledAt");
            }
            expiresAt = command.expiresAt();
        } else if (template.expirySeconds() != null) {
            expiresAt = firstRunAt.plusSeconds(template.expirySeconds());
        } else {
            expiresAt = null;
        }

        List<ResolvedStep> plan = resolvePlan(template, policy, variables);
        boolean immediatelyDue = !firstRunAt.isAfter(now);
        boolean noEligibleChannel = plan.stream().noneMatch(step -> recipient.isEligible(step.channel()));
        boolean suppressedNow = immediatelyDue && noEligibleChannel;

        String id = UUID.randomUUID().toString();
        Notification notification = new Notification(
                id, command.idempotencyKey(), requestHash, recipient.id(), template.templateKey(),
                policy.policyKey(), policy.version(), priority,
                suppressedNow ? NotificationStatus.SUPPRESSED : NotificationStatus.QUEUED,
                plan, 0, 0, firstRunAt, expiresAt, now, now,
                suppressedNow ? now : null, null, null, null, null,
                suppressedNow ? "NO_ELIGIBLE_CHANNEL" : null,
                suppressedNow ? "Recipient has no reachable channel in the fallback plan" : null
        );

        try {
            txTemplate.executeWithoutResult(tx -> {
                notificationRepository.insert(notification);
                if (suppressedNow) {
                    eventRepository.insert(id, EventType.NOTIFICATION_SUPPRESSED, null, null, null,
                            "Notification suppressed: recipient has no eligible channel in the fallback plan", now);
                } else {
                    String scheduledNote = firstRunAt.isAfter(now) ? "; scheduled for " + firstRunAt : "";
                    eventRepository.insert(id, EventType.NOTIFICATION_ACCEPTED, null, null, null,
                            "Notification accepted with policy " + policy.policyKey() + " v" + policy.version()
                                    + " (" + plan.size() + " step(s))" + scheduledNote, now);
                }
            });
        } catch (DataIntegrityViolationException ex) {
            // Two concurrent requests with the same idempotency key: the winner's row is now visible.
            Notification concurrent = notificationRepository.findByIdempotencyKey(command.idempotencyKey())
                    .orElseThrow(() -> ex);
            return replay(concurrent, requestHash);
        }

        metrics.notificationCreated(policy.policyKey(), notification.getStatus());
        return new NotificationCreation(notification, true);
    }

    @Transactional(readOnly = true)
    public NotificationDetail getDetail(String id) {
        Notification notification = notificationRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND",
                        "Notification not found: " + id));
        return detailOf(notification);
    }

    @Transactional(readOnly = true)
    public NotificationPage search(NotificationStatus status, String recipientId, int limit, int offset) {
        if (limit < 1 || limit > 100) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "limit must be between 1 and 100");
        }
        if (offset < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "offset must be >= 0");
        }
        List<Notification> items = notificationRepository.search(status, recipientId, limit, offset);
        long total = notificationRepository.count(status, recipientId);
        return new NotificationPage(items, total, limit, offset);
    }

    /**
     * Cancels a queued or awaiting-receipt notification. Cancellation stops all future retries and
     * fallback steps; already accepted messages cannot be recalled. Cancelling an already
     * cancelled notification is idempotent. While a provider call is in flight the request is
     * rejected with 409 so the outcome can be recorded cleanly first.
     */
    @Transactional
    public NotificationDetail cancel(String id) {
        Notification n = notificationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND",
                        "Notification not found: " + id));
        if (n.getStatus() == NotificationStatus.CANCELLED) {
            return detailOf(n);
        }
        if (n.getStatus().isTerminal()) {
            throw new ApiException(HttpStatus.CONFLICT, "CANNOT_CANCEL",
                    "Notification is already " + n.getStatus() + " and cannot be cancelled");
        }
        Instant now = clock.instant();
        if (n.getLockedBy() != null && n.getLockedUntil() != null && n.getLockedUntil().isAfter(now)) {
            throw new ApiException(HttpStatus.CONFLICT, "ATTEMPT_IN_FLIGHT",
                    "A delivery attempt is currently in progress; retry cancellation shortly");
        }
        if (n.hasCurrentStep()) {
            int stepIndex = n.getCurrentStepIndex();
            List<NotificationAttempt> openSending = attemptRepository.findOpenSending(n.getId(), stepIndex);
            for (NotificationAttempt orphan : openSending) {
                orphan.setStatus(AttemptStatus.FAILED);
                orphan.setErrorCode("CANCELLED_BY_CLIENT");
                orphan.setErrorMessage("Notification was cancelled after the worker lease expired");
                orphan.setCompletedAt(now);
                orphan.setUpdatedAt(now);
                attemptRepository.update(orphan);
                eventRepository.insert(n.getId(), EventType.ATTEMPT_FAILED, stepIndex, orphan.getId(),
                        orphan.getChannel(), "Orphaned attempt closed due to notification cancellation", now);
            }
        }
        n.markTerminal(NotificationStatus.CANCELLED, "CANCELLED_BY_CLIENT", "Cancelled by client", now);
        n.setUpdatedAt(now);
        notificationRepository.update(n);
        eventRepository.insert(n.getId(), EventType.NOTIFICATION_CANCELLED, null, null, null,
                "Notification cancelled by client; no further retries or fallback steps will run", now);
        metrics.notificationCompleted(NotificationStatus.CANCELLED, null, "CANCELLED_BY_CLIENT");
        return detailOf(n);
    }

    private NotificationCreation replay(Notification existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request payload");
        }
        return new NotificationCreation(existing, false);
    }

    private NotificationDetail detailOf(Notification notification) {
        return new NotificationDetail(
                notification,
                attemptRepository.findByNotificationId(notification.getId()),
                eventRepository.findByNotificationId(notification.getId())
        );
    }

    /**
     * Resolves the ordered policy steps against the template's channel variants, validates all
     * required variables for the channels in this plan, and renders immutable content snapshots.
     */
    private List<ResolvedStep> resolvePlan(NotificationTemplate template, FallbackPolicy policy,
                                           Map<String, String> variables) {
        if (policy.steps().isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "EMPTY_POLICY",
                    "Fallback policy " + policy.policyKey() + " has no steps");
        }

        Map<Channel, VariantText> texts = new LinkedHashMap<>();
        Set<String> requiredVariables = new TreeSet<>();

        for (PlanStep step : policy.steps()) {
            TemplateVariant variant = template.variants().get(step.channel());
            if (variant == null) {
                throw incompatible(template, policy, step.channel(),
                        "has no template variant for channel " + step.channel());
            }
            String subject = null;
            String title = null;
            String body = variant.body();
            switch (step.channel()) {
                case EMAIL -> {
                    if (!TextUtils.hasText(variant.subject()) || !TextUtils.hasText(body)) {
                        throw incompatible(template, policy, step.channel(),
                                "must define both subject and body for EMAIL");
                    }
                    subject = variant.subject();
                }
                case PUSH -> {
                    if (!TextUtils.hasText(variant.title()) || !TextUtils.hasText(body)) {
                        throw incompatible(template, policy, step.channel(),
                                "must define both title and body for PUSH");
                    }
                    title = variant.title();
                }
                case SMS -> {
                    if (!TextUtils.hasText(body)) {
                        throw incompatible(template, policy, step.channel(),
                                "must define body for SMS");
                    }
                }
            }
            texts.put(step.channel(), new VariantText(subject, title, body));
            if (subject != null) {
                requiredVariables.addAll(templateRenderer.placeholders(subject));
            }
            if (title != null) {
                requiredVariables.addAll(templateRenderer.placeholders(title));
            }
            requiredVariables.addAll(templateRenderer.placeholders(body));
        }

        Map<String, String> missing = new LinkedHashMap<>();
        for (String name : requiredVariables) {
            if (!variables.containsKey(name) || variables.get(name) == null) {
                missing.put(name, "required template variable is missing");
            }
        }
        if (!missing.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "MISSING_TEMPLATE_VARIABLES",
                    "Missing required template variable(s): " + String.join(", ", missing.keySet()), missing);
        }

        List<ResolvedStep> plan = new ArrayList<>();
        for (PlanStep step : policy.steps()) {
            VariantText text = texts.get(step.channel());
            MessageContent content = new MessageContent(
                    text.subject() == null ? null : templateRenderer.render(text.subject(), variables),
                    text.title() == null ? null : templateRenderer.render(text.title(), variables),
                    templateRenderer.render(text.body(), variables)
            );
            plan.add(ResolvedStep.from(step, content));
        }
        return List.copyOf(plan);
    }

    private static ApiException incompatible(NotificationTemplate template, FallbackPolicy policy,
                                             Channel channel, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TEMPLATE_POLICY_INCOMPATIBLE",
                "Template '" + template.templateKey() + "' is incompatible with policy '"
                        + policy.policyKey() + "' for " + channel + ": template " + detail);
    }

    private record VariantText(String subject, String title, String body) {
    }
}
