package io.github.notificationengine;

import io.github.notificationengine.channel.ChannelGateway;
import io.github.notificationengine.channel.ChannelSender;
import io.github.notificationengine.channel.SendCommand;
import io.github.notificationengine.channel.SendResult;
import io.github.notificationengine.config.EngineProperties;
import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.repository.AttemptRepository;
import io.github.notificationengine.repository.EventRepository;
import io.github.notificationengine.repository.RecipientRepository;
import io.github.notificationengine.service.NotificationMetrics;
import io.github.notificationengine.service.NotificationProcessor;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.service.NotificationWorkflow;
import io.github.notificationengine.service.QuietHoursCalculator;
import io.github.notificationengine.support.IntegrationTestBase;
import io.github.notificationengine.util.DestinationMasker;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/**
 * Verifies the lease/fencing-token protocol and crash recovery of the durable worker.
 */
class FencingAndRecoveryIntegrationTest extends IntegrationTestBase {

    @Autowired private RecipientRepository recipientRepository;
    @Autowired private EventRepository eventRepository;
    @Autowired private NotificationWorkflow workflow;
    @Autowired private NotificationMetrics metrics;
    @Autowired private QuietHoursCalculator quietHoursCalculator;
    @Autowired private EngineProperties engineProperties;
    @Autowired private TransactionTemplate txTemplate;
    @Autowired private MeterRegistry meterRegistry;

    @Test
    void staleWorkerCannotCommitAfterItsLeaseExpiresAndAnotherWorkerDeliversFallback() throws Exception {
        recipient("fence", "ok@example.com", "+15551234567", "device-1");
        Notification n = create("idem-fence", "fence", "order-shipped", orderShippedVariables());
        double leaseLostBefore = leaseLostCount();

        BlockingPushSender blockingPush = new BlockingPushSender();
        ChannelGateway blockingGateway = new ChannelGateway(List.of(blockingPush), engineProperties, clock);
        NotificationProcessor processorA = new NotificationProcessor(
                notificationRepository, attemptRepository, recipientRepository, eventRepository,
                blockingGateway, workflow, metrics, quietHoursCalculator, engineProperties, clock, txTemplate);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> inFlight = executor.submit(processorA::processDue);
            assertThat(blockingPush.entered.await(5, TimeUnit.SECONDS))
                    .as("worker A should reach the push provider call").isTrue();

            // Worker A has committed its SENDING attempt and is now blocked outside any transaction.
            NotificationService.NotificationDetail whileInFlight = notificationService.getDetail(n.getId());
            assertThat(whileInFlight.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
            assertThat(whileInFlight.notification().getLockedBy()).isNotBlank();
            assertThat(whileInFlight.attempts()).hasSize(1);
            NotificationAttempt inFlightAttempt = whileInFlight.attempts().get(0);
            assertThat(inFlightAttempt.getChannel()).isEqualTo(Channel.PUSH);
            assertThat(inFlightAttempt.getStatus()).isEqualTo(AttemptStatus.SENDING);

            // Worker A's lease expires. Worker B reclaims the row, recovers the orphaned SENDING
            // attempt, advances to SMS and delivers the notification.
            clock.advance(engineProperties.worker().leaseDuration());
            assertThat(notificationProcessor.processDue()).isEqualTo(1);

            NotificationService.NotificationDetail afterB = notificationService.getDetail(n.getId());
            assertThat(afterB.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
            assertThat(afterB.notification().getWinningChannel()).isEqualTo(Channel.SMS);
            assertThat(afterB.notification().getLockedBy()).isNull();
            assertThat(afterB.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus,
                            NotificationAttempt::getErrorCode, NotificationAttempt::getAttemptNumber)
                    .containsExactly(
                            tuple(Channel.PUSH, AttemptStatus.FAILED, "WORKER_LOST", 1),
                            tuple(Channel.SMS, AttemptStatus.DELIVERED, null, 1));

            // Now worker A's provider call finally returns "delivered". Its outcome and provider
            // message id must be discarded because it no longer owns the lease.
            blockingPush.release.countDown();
            assertThat(inFlight.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            blockingPush.release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        NotificationService.NotificationDetail afterA = notificationService.getDetail(n.getId());
        assertThat(afterA.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(afterA.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(afterA.notification().getWinningAttemptId()).isEqualTo(afterA.attempts().get(1).getId());
        assertThat(afterA.attempts()).hasSize(2);
        NotificationAttempt pushAttempt = afterA.attempts().get(0);
        assertThat(pushAttempt.getStatus()).isEqualTo(AttemptStatus.FAILED);
        assertThat(pushAttempt.getErrorCode()).isEqualTo("WORKER_LOST");
        assertThat(pushAttempt.getProviderMessageId()).isNull();
        assertThat(afterA.events().stream().filter(e -> e.eventType() == EventType.NOTIFICATION_SUCCEEDED).count())
                .isEqualTo(1);
        assertThat(afterA.events().stream().filter(e -> e.eventType() == EventType.NOTIFICATION_SUCCEEDED)
                .findFirst().orElseThrow().channel()).isEqualTo(Channel.SMS);
        assertThat(afterA.events().stream().filter(e -> e.eventType() == EventType.ATTEMPT_FAILED)
                .filter(e -> e.message().contains("worker lost")).count()).isEqualTo(1);
        assertThat(leaseLostCount()).isEqualTo(leaseLostBefore + 1);
    }

    @Test
    void orphanedAttemptWithRetriesRemainingIsRecoveredAndRetriedOnTheSameStep() {
        Instant t0 = clock.instant();
        recipient("f2", "ok@example.com", "+15550000002", null); // SMS always retryable, email works
        Notification n = create("idem-orphan-retry", "f2", "order-shipped", orderShippedVariables());

        // Reproduce the durable state left behind by a worker that crashed after committing its
        // SENDING attempt for step 1 (SMS, attempt 1) but before recording the provider outcome.
        n.setCurrentStepIndex(1);
        n.setAttemptsOnCurrentStep(1);
        n.setLockedBy("crashed-worker:1");
        n.setLockedUntil(t0.plusSeconds(30));
        n.setUpdatedAt(t0);
        notificationRepository.update(n);
        String orphanId = UUID.randomUUID().toString();
        attemptRepository.insert(new NotificationAttempt(
                orphanId, n.getId(), 1, 1, Channel.SMS,
                DestinationMasker.mask(Channel.SMS, "+15550000002"),
                n.getId() + ":s1:a1", null, AttemptStatus.SENDING, null, null,
                null, null, null, t0, t0));

        // While the crashed worker's lease is still valid, the notification is not claimable.
        assertThat(notificationProcessor.processDue()).isZero();

        // At lease expiry the worker reclaims the row, closes the orphan as WORKER_LOST and uses
        // the remaining retry budget on the same SMS step (attempt 2).
        clock.set(t0.plusSeconds(30));
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        NotificationService.NotificationDetail afterRecovery = notificationService.getDetail(n.getId());
        assertThat(afterRecovery.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(afterRecovery.notification().getCurrentStepIndex()).isEqualTo(2);
        assertThat(afterRecovery.notification().getNextRunAt()).isEqualTo(t0.plusSeconds(30));
        assertThat(afterRecovery.attempts()).extracting(NotificationAttempt::getId, NotificationAttempt::getChannel,
                        NotificationAttempt::getAttemptNumber, NotificationAttempt::getStatus,
                        NotificationAttempt::getErrorCode)
                .containsExactly(
                        tuple(orphanId, Channel.SMS, 1, AttemptStatus.FAILED, "WORKER_LOST"),
                        tuple(afterRecovery.attempts().get(1).getId(), Channel.SMS, 2, AttemptStatus.FAILED,
                                "SMS_TEMPORARILY_UNAVAILABLE"));
        assertThat(afterRecovery.events().stream().filter(e -> e.eventType() == EventType.ATTEMPT_FAILED)
                .filter(e -> e.stepIndex() == 1 && e.attemptId().equals(orphanId))
                .findFirst().orElseThrow().message()).contains("worker lost");
        assertThat(afterRecovery.events().stream().filter(e -> e.eventType() == EventType.FALLBACK_STARTED)
                .findFirst().orElseThrow().message()).contains("RETRYABLE_FAILURE", "SMS", "EMAIL");

        // Email then delivers immediately in the same clock instant.
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail delivered = notificationService.getDetail(n.getId());
        assertThat(delivered.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(delivered.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(delivered.notification().getCompletedAt()).isEqualTo(t0.plusSeconds(30));
        assertThat(notificationProcessor.processDue()).isZero();
    }

    @Test
    void leaseClaimsAreExclusiveUntilExpiryAndThenTransferable() {
        Instant t0 = clock.instant();
        Instant leaseUntil = t0.plusSeconds(30);
        recipient("f3", "ok@example.com", "+15551234567", "device-1");
        Notification n = create("idem-lease", "f3", "order-shipped", orderShippedVariables());

        assertThat(notificationRepository.findDueCandidateIds(t0, 10)).contains(n.getId());
        assertThat(notificationRepository.tryClaim(n.getId(), "worker-a:1", t0, leaseUntil)).isEqualTo(1);

        // A second worker (or a duplicate poll on the same worker) cannot claim a live lease.
        assertThat(notificationRepository.tryClaim(n.getId(), "worker-b:1", t0, leaseUntil)).isZero();
        assertThat(notificationRepository.findDueCandidateIds(t0.plusSeconds(29), 10)).doesNotContain(n.getId());
        assertThat(notificationRepository.tryClaim(n.getId(), "worker-b:1", t0.plusSeconds(29), leaseUntil)).isZero();

        // The lease is expired at its exact end instant and can be transferred to another owner.
        Instant expiry = t0.plusSeconds(30);
        assertThat(notificationRepository.findDueCandidateIds(expiry, 10)).contains(n.getId());
        assertThat(notificationRepository.tryClaim(n.getId(), "worker-b:1", expiry, expiry.plusSeconds(30)))
                .isEqualTo(1);
        Notification claimed = notificationRepository.findById(n.getId()).orElseThrow();
        assertThat(claimed.getLockedBy()).isEqualTo("worker-b:1");
        assertThat(claimed.getLockedUntil()).isEqualTo(expiry.plusSeconds(30));
    }

    @Test
    void cancellingAfterLeaseExpiryClosesOrphanedSendingAttempt() {
        Instant t0 = clock.instant();
        recipient("f4", "ok@example.com", "+15551234567", "device-1");
        Notification n = create("idem-cancel-orphan", "f4", "order-shipped", orderShippedVariables());

        n.setAttemptsOnCurrentStep(1);
        n.setLockedBy("crashed-worker:1");
        n.setLockedUntil(t0.plusSeconds(30));
        n.setUpdatedAt(t0);
        notificationRepository.update(n);
        String orphanId = UUID.randomUUID().toString();
        attemptRepository.insert(new NotificationAttempt(
                orphanId, n.getId(), 0, 1, Channel.PUSH,
                DestinationMasker.mask(Channel.PUSH, "device-1"),
                n.getId() + ":s0:a1", null, AttemptStatus.SENDING, null, null,
                null, null, null, t0, t0));

        clock.set(t0.plusSeconds(30));
        NotificationService.NotificationDetail cancelled = notificationService.cancel(n.getId());

        assertThat(cancelled.notification().getStatus()).isEqualTo(NotificationStatus.CANCELLED);
        assertThat(cancelled.attempts()).hasSize(1);
        NotificationAttempt attempt = cancelled.attempts().get(0);
        assertThat(attempt.getId()).isEqualTo(orphanId);
        assertThat(attempt.getStatus()).isEqualTo(AttemptStatus.FAILED);
        assertThat(attempt.getErrorCode()).isEqualTo("CANCELLED_BY_CLIENT");
        assertThat(attempt.getCompletedAt()).isEqualTo(t0.plusSeconds(30));
        assertThat(cancelled.events()).anyMatch(e -> e.eventType() == EventType.ATTEMPT_FAILED
                && orphanId.equals(e.attemptId()));
    }

    @Test
    void batchProcessingClaimsEachNotificationWithFreshLease() {
        Instant t0 = clock.instant();
        recipient("f5a", "ok@example.com", "+15551234567", "device-1");
        recipient("f5b", "ok@example.com", "+15551234567", "device-2");
        Notification first = create("idem-batch-1", "f5a", "order-shipped", orderShippedVariables());
        Notification second = create("idem-batch-2", "f5b", "order-shipped", orderShippedVariables());

        Duration leaseDuration = engineProperties.worker().leaseDuration();
        AtomicInteger callCount = new AtomicInteger();
        ChannelSender slowPush = new ChannelSender() {
            @Override
            public Channel channel() {
                return Channel.PUSH;
            }

            @Override
            public SendResult send(SendCommand command) {
                int idx = callCount.incrementAndGet();
                if (idx == 1) {
                    // Simulate slow send on the first notification that exceeds one lease duration.
                    clock.advance(leaseDuration.plusSeconds(5));
                } else {
                    // The second notification must have received a fresh lease based on the new clock time.
                    Notification current = notificationRepository.findById(command.notificationId()).orElseThrow();
                    assertThat(current.getLockedUntil()).isEqualTo(clock.instant().plus(leaseDuration));
                }
                return SendResult.delivered("slow-msg-" + idx);
            }
        };
        ChannelGateway gateway = new ChannelGateway(List.of(slowPush), engineProperties, clock);
        NotificationProcessor processor = new NotificationProcessor(
                notificationRepository, attemptRepository, recipientRepository, eventRepository,
                gateway, workflow, metrics, quietHoursCalculator, engineProperties, clock, txTemplate);

        assertThat(processor.processDue()).isEqualTo(2);
        assertThat(notificationService.getDetail(first.getId()).notification().getStatus())
                .isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(notificationService.getDetail(second.getId()).notification().getStatus())
                .isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(clock.instant()).isEqualTo(t0.plus(leaseDuration).plusSeconds(5));
    }

    private double leaseLostCount() {
        var counter = meterRegistry.find("notifications.lease_lost").counter();
        return counter == null ? 0.0 : counter.count();
    }

    /** Push adapter that blocks inside the provider call until the test releases it. */
    private static final class BlockingPushSender implements ChannelSender {

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Channel channel() {
            return Channel.PUSH;
        }

        @Override
        public SendResult send(SendCommand command) {
            calls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to be released");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while blocked in provider call", ex);
            }
            return SendResult.delivered("blocking-push-message-1");
        }
    }
}
