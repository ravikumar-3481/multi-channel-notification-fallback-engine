package io.github.notificationengine.channel;

import io.github.notificationengine.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderCircuitBreakerTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"), ZoneOffset.UTC);

    private ProviderCircuitBreaker breaker(int threshold) {
        return new ProviderCircuitBreaker("PUSH", threshold, Duration.ofSeconds(30), 1, clock);
    }

    @Test
    void opensAfterConsecutiveProviderFailures() {
        ProviderCircuitBreaker breaker = breaker(2);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);

        assertThat(breaker.tryAcquire()).isTrue();
        breaker.onProviderFailure();
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);

        assertThat(breaker.tryAcquire()).isTrue();
        breaker.onProviderFailure();
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.OPEN);

        assertThat(breaker.tryAcquire()).isFalse();
    }

    @Test
    void successResetsTheFailureCount() {
        ProviderCircuitBreaker breaker = breaker(2);

        breaker.onProviderFailure();
        breaker.onProviderReachable();
        breaker.onProviderFailure();

        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
        assertThat(breaker.tryAcquire()).isTrue();
    }

    @Test
    void transitionsToHalfOpenAfterCoolDownAndAllowsLimitedProbes() {
        ProviderCircuitBreaker breaker = breaker(1);
        breaker.onProviderFailure();
        assertThat(breaker.tryAcquire()).isFalse();

        clock.advance(Duration.ofSeconds(29));
        assertThat(breaker.tryAcquire()).isFalse();

        clock.advance(Duration.ofSeconds(1));
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.HALF_OPEN);

        // One probe slot is granted; a concurrent caller is rejected while it is in flight.
        assertThat(breaker.tryAcquire()).isTrue();
        assertThat(breaker.tryAcquire()).isFalse();

        breaker.onProviderReachable();
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
        assertThat(breaker.tryAcquire()).isTrue();
        // Failure count was reset, so one failure does not immediately reopen a threshold-2 breaker.
        ProviderCircuitBreaker thresholdTwo = breaker(2);
        thresholdTwo.onProviderFailure();
        thresholdTwo.onProviderReachable();
        thresholdTwo.onProviderFailure();
        assertThat(thresholdTwo.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
    }

    @Test
    void failedHalfOpenProbeReopensCircuitForAnotherCoolDown() {
        ProviderCircuitBreaker breaker = breaker(1);
        breaker.onProviderFailure();
        clock.advance(Duration.ofSeconds(30));
        assertThat(breaker.tryAcquire()).isTrue();

        breaker.onProviderFailure();
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquire()).isFalse();

        clock.advance(Duration.ofSeconds(29));
        assertThat(breaker.tryAcquire()).isFalse();
        clock.advance(Duration.ofSeconds(1));
        assertThat(breaker.tryAcquire()).isTrue();
    }

    @Test
    void resetClosesTheCircuit() {
        ProviderCircuitBreaker breaker = breaker(1);
        breaker.onProviderFailure();
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.OPEN);

        breaker.reset();

        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
        assertThat(breaker.tryAcquire()).isTrue();
    }

    @Test
    void staleCallFromBeforeOpenCannotCloseOrReopenHalfOpenCircuit() {
        ProviderCircuitBreaker breaker = breaker(1);
        long staleToken = breaker.acquireToken();
        assertThat(staleToken).isGreaterThanOrEqualTo(0);

        // Another call trips the breaker OPEN; after cooldown, a half-open probe is acquired.
        long trippingToken = breaker.acquireToken();
        breaker.onProviderFailure(trippingToken);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.OPEN);

        clock.advance(Duration.ofSeconds(30));
        long probeToken = breaker.acquireToken();
        assertThat(probeToken).isGreaterThanOrEqualTo(0);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.HALF_OPEN);

        // Stale pre-open outcomes must not prematurely close or reopen the half-open breaker.
        breaker.onProviderReachable(staleToken);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.acquireToken()).isEqualTo(-1L);

        breaker.onProviderFailure(staleToken);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.HALF_OPEN);

        // The actual half-open probe closes the circuit cleanly.
        breaker.onProviderReachable(probeToken);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
    }

    @Test
    void lateSecondHalfOpenProbeFailureDoesNotCountAgainstNewlyClosedCircuit() {
        ProviderCircuitBreaker breaker = new ProviderCircuitBreaker("SMS", 1, Duration.ofSeconds(30), 2, clock);
        long trippingToken = breaker.acquireToken();
        breaker.onProviderFailure(trippingToken);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.OPEN);

        clock.advance(Duration.ofSeconds(30));
        long probe1 = breaker.acquireToken();
        long probe2 = breaker.acquireToken();
        assertThat(probe1).isGreaterThanOrEqualTo(0);
        assertThat(probe2).isGreaterThanOrEqualTo(0);

        // Probe 1 succeeds and closes the circuit; probe 2 failing later must be ignored.
        breaker.onProviderReachable(probe1);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);

        breaker.onProviderFailure(probe2);
        assertThat(breaker.state()).isEqualTo(ProviderCircuitBreaker.State.CLOSED);
    }
}
