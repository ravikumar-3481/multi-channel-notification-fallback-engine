package io.github.notificationengine;

import io.github.notificationengine.api.ApiException;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.Priority;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class IntakeAndIdempotencyIntegrationTest extends IntegrationTestBase {

    @Test
    void duplicateIdempotencyKeyWithSamePayloadReturnsTheOriginalNotification() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");
        NotificationService.CreateNotificationCommand command = new NotificationService.CreateNotificationCommand(
                "idem-same", "r1", "order-shipped", orderShippedVariables(), null, null, null, null);

        NotificationService.NotificationCreation first = notificationService.create(command);
        NotificationService.NotificationCreation second = notificationService.create(command);

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.notification().getId()).isEqualTo(first.notification().getId());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isEqualTo(1);
        assertThat(notificationService.getDetail(first.notification().getId()).events())
                .extracting(e -> e.eventType().name())
                .containsExactly("NOTIFICATION_ACCEPTED");

        // Variable ordering is not semantically meaningful, so it must not break idempotency.
        Map<String, String> reordered = new LinkedHashMap<>();
        reordered.put("trackingUrl", "https://track.example/ORD-1001");
        reordered.put("orderId", "ORD-1001");
        reordered.put("name", "Asha");
        NotificationService.NotificationCreation third = notificationService.create(
                new NotificationService.CreateNotificationCommand(
                        "idem-same", "r1", "order-shipped", reordered, null, null, null, null));
        assertThat(third.created()).isFalse();
        assertThat(third.notification().getId()).isEqualTo(first.notification().getId());
    }

    @Test
    void reusingIdempotencyKeyWithDifferentPayloadIsRejected() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");
        create("idem-conflict", "r1", "order-shipped", orderShippedVariables());

        ApiException changedVariable = catchThrowableOfType(() -> create("idem-conflict", "r1", "order-shipped",
                Map.of("name", "Asha", "orderId", "ORD-9999", "trackingUrl", "https://track.example/ORD-9999")),
                ApiException.class);
        assertThat(changedVariable.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(changedVariable.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        ApiException changedTemplate = catchThrowableOfType(() -> create("idem-conflict", "r1", "payment-failed",
                Map.of("name", "Asha", "amount", "$10", "invoiceId", "INV-1")), ApiException.class);
        assertThat(changedTemplate.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        ApiException changedExpiry = catchThrowableOfType(() -> create("idem-conflict", "r1", "order-shipped",
                orderShippedVariables(), null, null, null, clock.instant().plus(Duration.ofMinutes(5))),
                ApiException.class);
        assertThat(changedExpiry.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isEqualTo(1);
    }

    @Test
    void concurrentRequestsWithTheSameKeyConvergeOnOneNotification() throws Exception {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");
        NotificationService.CreateNotificationCommand command = new NotificationService.CreateNotificationCommand(
                "idem-race", "r1", "order-shipped", orderShippedVariables(), null, null, null, null);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            java.util.List<Future<NotificationService.NotificationCreation>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return notificationService.create(command);
                }));
            }
            start.countDown();
            java.util.Set<String> ids = new java.util.HashSet<>();
            int createdCount = 0;
            for (Future<NotificationService.NotificationCreation> future : futures) {
                NotificationService.NotificationCreation creation = future.get(15, TimeUnit.SECONDS);
                ids.add(creation.notification().getId());
                if (creation.created()) {
                    createdCount++;
                }
            }
            assertThat(createdCount).isEqualTo(1);
            assertThat(ids).hasSize(1);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void planIsSnapshottedAtIntakeAndUnaffectedByLaterCatalogChanges() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");
        String originalTitle = jdbcTemplate.queryForObject(
                "SELECT title FROM template_variants WHERE template_key = 'order-shipped' AND channel = 'PUSH'",
                String.class);
        Integer originalMaxAttempts = jdbcTemplate.queryForObject(
                "SELECT max_attempts FROM policy_steps WHERE policy_key = 'TRANSACTIONAL' AND step_index = 0",
                Integer.class);
        try {
            // In-flight notification is scheduled for later, so it has not been processed yet.
            Instant scheduledAt = clock.instant().plus(Duration.ofMinutes(10));
            Notification inFlight = create("idem-snapshot", "r1", "order-shipped", orderShippedVariables(),
                    null, null, scheduledAt, null);

            jdbcTemplate.update(
                    "UPDATE template_variants SET title = ? WHERE template_key = 'order-shipped' AND channel = 'PUSH'",
                    "CHANGED {{orderId}}");
            jdbcTemplate.update(
                    "UPDATE policy_steps SET max_attempts = 99 WHERE policy_key = 'TRANSACTIONAL' AND step_index = 0");

            // A notification created after the catalog change picks up the new configuration.
            Notification afterChange = create("idem-snapshot-new", "r1", "order-shipped", orderShippedVariables());
            assertThat(afterChange.getPlan().get(0).content().title()).isEqualTo("CHANGED ORD-1001");
            assertThat(afterChange.getPlan().get(0).maxAttempts()).isEqualTo(99);
            notificationService.cancel(afterChange.getId());

            clock.set(scheduledAt);
            NotificationService.NotificationDetail delivered = drainUntilTerminal(inFlight.getId());

            assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
            // originalTitle is the raw template ("Order {{orderId}} shipped"); the snapshot holds
            // the content rendered at intake, unaffected by the later catalog edit.
            assertThat(originalTitle).isEqualTo("Order {{orderId}} shipped");
            assertThat(delivered.notification().getPlan().get(0).content().title())
                    .isEqualTo("Order ORD-1001 shipped");
            assertThat(delivered.notification().getPlan().get(0).maxAttempts()).isEqualTo(originalMaxAttempts);
            assertThat(delivered.attempts()).hasSize(1);
            assertThat(delivered.attempts().get(0).getAttemptNumber()).isEqualTo(1);
        } finally {
            jdbcTemplate.update(
                    "UPDATE template_variants SET title = ? WHERE template_key = 'order-shipped' AND channel = 'PUSH'",
                    originalTitle);
            jdbcTemplate.update(
                    "UPDATE policy_steps SET max_attempts = ? WHERE policy_key = 'TRANSACTIONAL' AND step_index = 0",
                    originalMaxAttempts);
        }
    }

    @Test
    void rejectsPriorityEscalationButAllowsDowngrade() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");

        ApiException escalatedDigest = catchThrowableOfType(() -> create("idem-prio-1", "r1", "weekly-digest",
                digestVariables(), Priority.NORMAL, null, null, null), ApiException.class);
        assertThat(escalatedDigest.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(escalatedDigest.code()).isEqualTo("PRIORITY_ESCALATION_NOT_ALLOWED");
        assertThat(escalatedDigest.getMessage()).contains("NORMAL", "LOW", "weekly-digest");

        ApiException criticalOrder = catchThrowableOfType(() -> create("idem-prio-2", "r1", "order-shipped",
                orderShippedVariables(), Priority.CRITICAL, null, null, null), ApiException.class);
        assertThat(criticalOrder.code()).isEqualTo("PRIORITY_ESCALATION_NOT_ALLOWED");

        ApiException highOrder = catchThrowableOfType(() -> create("idem-prio-2b", "r1", "order-shipped",
                orderShippedVariables(), Priority.HIGH, null, null, null), ApiException.class);
        assertThat(highOrder.code()).isEqualTo("PRIORITY_ESCALATION_NOT_ALLOWED");

        ApiException criticalOtp = catchThrowableOfType(() -> create("idem-prio-2c", "r1", "otp-code",
                otpVariables(), Priority.CRITICAL, null, null, null), ApiException.class);
        assertThat(criticalOtp).isNull(); // CRITICAL is the template default for otp-code

        Notification digestAtDefault = create("idem-prio-3", "r1", "weekly-digest", digestVariables(),
                Priority.LOW, null, null, null);
        assertThat(digestAtDefault.getPriority()).isEqualTo(Priority.LOW);

        // Downgrading (requesting a lower priority than the template default) is allowed.
        Notification downgradedOrder = create("idem-prio-4", "r1", "order-shipped", orderShippedVariables(),
                Priority.LOW, null, null, null);
        assertThat(downgradedOrder.getPriority()).isEqualTo(Priority.LOW);

        Notification downgradedOtp = create("idem-prio-5", "r1", "otp-code", otpVariables(),
                Priority.HIGH, null, null, null);
        assertThat(downgradedOtp.getPriority()).isEqualTo(Priority.HIGH);
    }

    @Test
    void missingTemplateVariablesAreReportedTogetherWithFieldErrors() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");

        ApiException missing = catchThrowableOfType(() -> create("idem-missing", "r1", "order-shipped",
                Map.of("orderId", "ORD-1")), ApiException.class);

        assertThat(missing.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(missing.code()).isEqualTo("MISSING_TEMPLATE_VARIABLES");
        assertThat(missing.errors()).containsOnlyKeys("name", "trackingUrl");

        // Variables used only by channels that are not part of the chosen policy are not required.
        Notification digest = create("idem-digest-policy", "r1", "weekly-digest", digestVariables(),
                null, "ENGAGEMENT", null, null);
        assertThat(digest.getPolicyKey()).isEqualTo("ENGAGEMENT");
        assertThat(digest.getPlan()).extracting(s -> s.channel()).containsExactly(Channel.EMAIL, Channel.PUSH);
    }

    @Test
    void rejectsIncompatibleTemplatePolicyAndUnknownCatalogEntries() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");

        ApiException incompatible = catchThrowableOfType(() -> create("idem-incompatible", "r1", "weekly-digest",
                digestVariables(), null, "TRANSACTIONAL", null, null), ApiException.class);
        assertThat(incompatible.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(incompatible.code()).isEqualTo("TEMPLATE_POLICY_INCOMPATIBLE");
        assertThat(incompatible.getMessage()).contains("SMS");

        ApiException unknownTemplate = catchThrowableOfType(() -> create("idem-unknown-template", "r1",
                "does-not-exist", Map.of()), ApiException.class);
        assertThat(unknownTemplate.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(unknownTemplate.code()).isEqualTo("TEMPLATE_NOT_FOUND");

        ApiException unknownPolicy = catchThrowableOfType(() -> create("idem-unknown-policy", "r1", "order-shipped",
                orderShippedVariables(), null, "NO_SUCH_POLICY", null, null), ApiException.class);
        assertThat(unknownPolicy.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(unknownPolicy.code()).isEqualTo("POLICY_NOT_FOUND");

        ApiException unknownRecipient = catchThrowableOfType(() -> create("idem-unknown-recipient", "ghost",
                "order-shipped", orderShippedVariables()), ApiException.class);
        assertThat(unknownRecipient.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknownRecipient.code()).isEqualTo("RECIPIENT_NOT_FOUND");

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isZero();
    }

    @Test
    void validatesScheduleExpiryAndAppliesTemplateDefaults() {
        recipient("r1", "asha@example.com", "+15551234567", "device-1");
        Instant now = clock.instant();

        ApiException expiredInPast = catchThrowableOfType(() -> create("idem-exp-1", "r1", "order-shipped",
                orderShippedVariables(), null, null, null, now.minusSeconds(1)), ApiException.class);
        assertThat(expiredInPast.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(expiredInPast.code()).isEqualTo("INVALID_EXPIRY");

        Instant scheduledAt = now.plus(Duration.ofHours(1));
        ApiException expiryBeforeSchedule = catchThrowableOfType(() -> create("idem-exp-2", "r1", "order-shipped",
                orderShippedVariables(), null, null, scheduledAt, scheduledAt), ApiException.class);
        assertThat(expiryBeforeSchedule.code()).isEqualTo("INVALID_EXPIRY");

        Notification scheduledWithDefaultExpiry = create("idem-exp-3", "r1", "order-shipped",
                orderShippedVariables(), null, null, scheduledAt, null);
        assertThat(scheduledWithDefaultExpiry.getNextRunAt()).isEqualTo(scheduledAt);
        assertThat(scheduledWithDefaultExpiry.getExpiresAt()).isEqualTo(scheduledAt.plusSeconds(604800));

        Notification otpDefaultExpiry = create("idem-exp-4", "r1", "otp-code", otpVariables());
        assertThat(otpDefaultExpiry.getExpiresAt()).isEqualTo(now.plusSeconds(300));
        assertThat(otpDefaultExpiry.getPriority()).isEqualTo(Priority.CRITICAL);
        assertThat(otpDefaultExpiry.getPolicyKey()).isEqualTo("CRITICAL_SECURITY");

        Instant explicitExpiry = now.plus(Duration.ofSeconds(45));
        Notification explicit = create("idem-exp-5", "r1", "order-shipped", orderShippedVariables(),
                null, null, null, explicitExpiry);
        assertThat(explicit.getExpiresAt()).isEqualTo(explicitExpiry);
        assertThat(explicit.getNextRunAt()).isEqualTo(now);

        Notification pastSchedule = create("idem-exp-6", "r1", "order-shipped", orderShippedVariables(),
                null, null, now.minus(Duration.ofMinutes(5)), null);
        assertThat(pastSchedule.getNextRunAt()).isEqualTo(now);
    }

    @Test
    void scheduledNotificationForUnreachableRecipientIsNotSuppressedAtIntake() {
        recipient("r-unreachable", null, null, null);

        Notification scheduled = create("idem-sched-unreachable", "r-unreachable", "order-shipped",
                orderShippedVariables(), null, null, clock.instant().plus(Duration.ofMinutes(30)), null);
        assertThat(scheduled.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(scheduled.getCompletedAt()).isNull();

        Notification immediate = create("idem-now-unreachable", "r-unreachable", "order-shipped",
                orderShippedVariables());
        assertThat(immediate.getStatus()).isEqualTo(NotificationStatus.SUPPRESSED);
    }
}
