package io.github.notificationengine.channel;

import io.github.notificationengine.config.EngineProperties;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.SendOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single entry point for sending on a channel. Applies exception translation and the
 * per-provider circuit breaker around the configured {@link ChannelSender} adapters.
 */
@Component
public class ChannelGateway {

    private static final Logger log = LoggerFactory.getLogger(ChannelGateway.class);
    public static final String CIRCUIT_OPEN_CODE = "PROVIDER_CIRCUIT_OPEN";

    private final Map<Channel, ChannelSender> senders = new EnumMap<>(Channel.class);
    private final Map<Channel, ProviderCircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final EngineProperties properties;
    private final Clock clock;

    public ChannelGateway(List<ChannelSender> channelSenders, EngineProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        for (ChannelSender sender : channelSenders) {
            ChannelSender previous = senders.put(sender.channel(), sender);
            if (previous != null) {
                throw new IllegalStateException("Multiple senders registered for channel " + sender.channel());
            }
        }
    }

    public SendResult send(SendCommand command) {
        ChannelSender sender = senders.get(command.channel());
        if (sender == null) {
            return SendResult.permanentFailure("CHANNEL_NOT_CONFIGURED",
                    "No sender adapter is configured for channel " + command.channel());
        }
        EngineProperties.CircuitBreaker config = properties.circuitBreaker();
        if (!config.enabled()) {
            return invokeSafely(sender, command);
        }

        ProviderCircuitBreaker breaker = breakers.computeIfAbsent(command.channel(), channel ->
                new ProviderCircuitBreaker(channel.name(), config.failureThreshold(), config.openDuration(),
                        config.halfOpenMaxCalls(), clock));
        long token = breaker.acquireToken();
        if (token < 0) {
            // Fail fast to the next fallback channel instead of burning retries on an open circuit.
            return SendResult.permanentFailure(CIRCUIT_OPEN_CODE,
                    "Circuit breaker is open for " + command.channel());
        }

        SendResult result = invokeSafely(sender, command);
        if (result.outcome() == SendOutcome.RETRYABLE_FAILURE || result.outcome() == SendOutcome.RATE_LIMITED) {
            breaker.onProviderFailure(token);
        } else {
            // DELIVERED, ACCEPTED and PERMANENT_FAILURE all prove the provider is reachable.
            breaker.onProviderReachable(token);
        }
        return result;
    }

    private SendResult invokeSafely(ChannelSender sender, SendCommand command) {
        try {
            SendResult result = sender.send(command);
            return result == null || result.outcome() == null
                    ? SendResult.retryableFailure("PROVIDER_EMPTY_RESPONSE", "Provider returned no usable result")
                    : result;
        } catch (RuntimeException ex) {
            log.warn("Provider call failed unexpectedly channel={} notificationId={} error={}",
                    command.channel(), command.notificationId(), ex.toString());
            return SendResult.retryableFailure("PROVIDER_EXCEPTION", "Provider call threw " + ex.getClass().getSimpleName());
        }
    }

    public Map<Channel, ProviderCircuitBreaker.State> circuitStates() {
        Map<Channel, ProviderCircuitBreaker.State> states = new EnumMap<>(Channel.class);
        for (Channel channel : Channel.values()) {
            ProviderCircuitBreaker breaker = breakers.get(channel);
            states.put(channel, breaker == null ? ProviderCircuitBreaker.State.CLOSED : breaker.state());
        }
        return states;
    }

    /** Closes all breakers. Useful for tests and operational runbooks. */
    public void resetCircuitBreakers() {
        breakers.values().forEach(ProviderCircuitBreaker::reset);
    }
}
