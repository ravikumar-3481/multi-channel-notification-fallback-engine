package io.github.notificationengine;

import io.github.notificationengine.channel.ChannelGateway;
import io.github.notificationengine.channel.ProviderCircuitBreaker;
import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationAttempt;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

class CircuitBreakerIntegrationTest extends IntegrationTestBase {

    @Test
    void permanentBusinessFailuresDoNotOpenTheCircuit() {
        recipient("cb-perm", "ok@example.com", "+15550001001", "invalid-token");

        for (int i = 0; i < 6; i++) {
            Notification n = create("idem-cb-perm-" + i, "cb-perm", "order-shipped", orderShippedVariables());
            NotificationService.NotificationDetail detail = drainUntilTerminal(n.getId());

            assertThat(detail.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
            assertThat(detail.notification().getWinningChannel()).isEqualTo(Channel.SMS);
            assertThat(detail.attempts().get(0).getErrorCode()).isEqualTo("PUSH_TOKEN_INVALID");
        }

        // Six permanent push rejections exceed the threshold of five, yet the provider itself is
        // reachable, so the push breaker must remain closed.
        assertThat(channelGateway.circuitStates().get(Channel.PUSH)).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
        assertThat(channelGateway.circuitStates().get(Channel.SMS)).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
    }

    @Test
    void openCircuitFailsFastToFallbackAndClosesAfterCooldownProbeSucceeds() {
        recipient("cb-retry", "ok@example.com", "+15550000002", null); // SMS always retryable, email works
        java.time.Instant t0 = clock.instant();

        // Notification 1: two SMS provider failures (total 2), then email delivers.
        Notification n1 = create("idem-cb-1", "cb-retry", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(5));
        NotificationService.NotificationDetail d1 = drainUntilTerminal(n1.getId());
        assertThat(d1.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(channelGateway.circuitStates().get(Channel.SMS)).isEqualTo(ProviderCircuitBreaker.State.CLOSED);

        // Notification 2: two more failures (total 4), breaker still closed, then email delivers.
        Notification n2 = create("idem-cb-2", "cb-retry", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(5));
        NotificationService.NotificationDetail d2 = drainUntilTerminal(n2.getId());
        assertThat(d2.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(channelGateway.circuitStates().get(Channel.SMS)).isEqualTo(ProviderCircuitBreaker.State.CLOSED);

        // Notification 3: the fifth provider failure opens the SMS circuit at t0 + 10s.
        Notification n3 = create("idem-cb-3", "cb-retry", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail waiting = notificationService.getDetail(n3.getId());
        assertThat(waiting.notification().getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(waiting.notification().getNextRunAt()).isEqualTo(clock.instant().plusSeconds(5));
        assertThat(waiting.attempts()).hasSize(2);
        assertThat(channelGateway.circuitStates().get(Channel.SMS)).isEqualTo(ProviderCircuitBreaker.State.OPEN);

        // The already-scheduled retry runs once, is rejected locally without calling the provider,
        // and therefore falls through to email immediately.
        clock.advance(Duration.ofSeconds(5));
        NotificationService.NotificationDetail d3 = drainUntilTerminal(n3.getId());
        assertThat(d3.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(d3.notification().getWinningChannel()).isEqualTo(Channel.EMAIL);
        assertThat(d3.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus,
                        NotificationAttempt::getErrorCode)
                .containsExactly(
                        tuple(Channel.PUSH, AttemptStatus.SKIPPED, "NO_DESTINATION"),
                        tuple(Channel.SMS, AttemptStatus.FAILED, "SMS_TEMPORARILY_UNAVAILABLE"),
                        tuple(Channel.SMS, AttemptStatus.FAILED, ChannelGateway.CIRCUIT_OPEN_CODE),
                        tuple(Channel.EMAIL, AttemptStatus.DELIVERED, null));
        assertThat(d3.events()).anyMatch(e -> e.eventType() == EventType.FALLBACK_STARTED
                && e.message().contains("PROVIDER_CIRCUIT_OPEN")
                && e.message().contains("PERMANENT_FAILURE"));

        // The circuit opened at t0 + 10s and cools down for 30s, so at t0 + 15s it is still open.
        assertThat(channelGateway.circuitStates().get(Channel.SMS)).isEqualTo(ProviderCircuitBreaker.State.OPEN);

        // At t0 + 40s the breaker is ready for a half-open probe. A healthy SMS recipient succeeds
        // on that probe and closes the circuit again.
        recipient("cb-ok", "ok@example.com", "+15550001002", null);
        Notification n4 = create("idem-cb-4", "cb-ok", "order-shipped", orderShippedVariables());
        clock.advance(Duration.ofSeconds(25));
        assertThat(clock.instant()).isEqualTo(t0.plusSeconds(40));
        assertThat(channelGateway.circuitStates().get(Channel.SMS))
                .isEqualTo(ProviderCircuitBreaker.State.HALF_OPEN);

        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail d4 = notificationService.getDetail(n4.getId());
        assertThat(d4.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(d4.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(d4.attempts()).extracting(NotificationAttempt::getChannel, NotificationAttempt::getStatus)
                .containsExactly(
                        tuple(Channel.PUSH, AttemptStatus.SKIPPED),
                        tuple(Channel.SMS, AttemptStatus.DELIVERED));
        assertThat(channelGateway.circuitStates().get(Channel.SMS))
                .isEqualTo(ProviderCircuitBreaker.State.CLOSED);
        // All four notifications are terminal, so there is no more due work.
        assertThat(notificationProcessor.processDue()).isZero();
    }
}
