package io.github.notificationengine.channel;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Per-instance circuit breaker protecting a channel provider. It is intentionally small and
 * dependency-free; swap in Resilience4j (or a distributed store) when running many nodes.
 */
public final class ProviderCircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final String name;
    private final int failureThreshold;
    private final Duration openDuration;
    private final int halfOpenMaxCalls;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveProviderFailures;
    private Instant openedAt;
    private int halfOpenProbesInFlight;
    private long epoch;

    public ProviderCircuitBreaker(String name, int failureThreshold, Duration openDuration,
                                  int halfOpenMaxCalls, Clock clock) {
        this.name = name;
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openDuration = openDuration;
        this.halfOpenMaxCalls = Math.max(1, halfOpenMaxCalls);
        this.clock = clock;
    }

    /**
     * Attempts to acquire permission to call the provider.
     *
     * @return a non-negative generation token when the caller may invoke the provider, or
     *         {@code -1} when the circuit is open or all half-open probe slots are already in use.
     *         Pass the returned token to {@link #onProviderReachable(long)} or
     *         {@link #onProviderFailure(long)} so stale calls cannot corrupt a newer state.
     */
    public synchronized long acquireToken() {
        Instant now = clock.instant();
        if (state == State.OPEN) {
            if (openedAt != null && !now.isBefore(openedAt.plus(openDuration))) {
                state = State.HALF_OPEN;
                halfOpenProbesInFlight = 1;
                epoch++;
                return epoch;
            }
            return -1L;
        }
        if (state == State.HALF_OPEN) {
            if (halfOpenProbesInFlight >= halfOpenMaxCalls) {
                return -1L;
            }
            halfOpenProbesInFlight++;
            return epoch;
        }
        return epoch;
    }

    /**
     * @return true when the caller may invoke the provider; false when the circuit is open
     *         or all half-open probe slots are already in use.
     */
    public synchronized boolean tryAcquire() {
        return acquireToken() >= 0;
    }

    /** Provider responded definitively (delivered, accepted, or business rejection). */
    public synchronized void onProviderReachable() {
        onProviderReachable(epoch);
    }

    /**
     * Records a definitive response for the given acquisition token. Outcomes from a previous
     * state epoch (for example a slow pre-open call finishing during a half-open probe) are ignored.
     */
    public synchronized void onProviderReachable(long token) {
        if (token != epoch) {
            return;
        }
        if (state != State.CLOSED) {
            epoch++;
        }
        state = State.CLOSED;
        consecutiveProviderFailures = 0;
        openedAt = null;
        halfOpenProbesInFlight = 0;
    }

    /** Provider timed out, errored transiently, or rate limited the call. */
    public synchronized void onProviderFailure() {
        onProviderFailure(epoch);
    }

    /**
     * Records a provider failure for the given acquisition token. Outcomes from a previous
     * state epoch are ignored so stale calls cannot prematurely reopen or trip the breaker.
     */
    public synchronized void onProviderFailure(long token) {
        if (token != epoch) {
            return;
        }
        Instant now = clock.instant();
        if (state == State.HALF_OPEN) {
            state = State.OPEN;
            openedAt = now;
            halfOpenProbesInFlight = 0;
            consecutiveProviderFailures = failureThreshold;
            epoch++;
            return;
        }
        if (state == State.CLOSED) {
            consecutiveProviderFailures++;
            if (consecutiveProviderFailures >= failureThreshold) {
                state = State.OPEN;
                openedAt = now;
                epoch++;
            }
        }
    }

    public synchronized State state() {
        if (state == State.OPEN && openedAt != null && !clock.instant().isBefore(openedAt.plus(openDuration))) {
            // Time has elapsed, but the transition to HALF_OPEN happens on the next probe.
            return State.HALF_OPEN;
        }
        return state;
    }

    public String name() {
        return name;
    }

    public synchronized void reset() {
        state = State.CLOSED;
        consecutiveProviderFailures = 0;
        openedAt = null;
        halfOpenProbesInFlight = 0;
        epoch++;
    }
}
