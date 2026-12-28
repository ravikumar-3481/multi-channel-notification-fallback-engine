package io.github.notificationengine.channel.simulated;

import io.github.notificationengine.channel.ChannelSender;
import io.github.notificationengine.channel.SendCommand;
import io.github.notificationengine.channel.SendResult;
import io.github.notificationengine.domain.Channel;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

/**
 * Deterministic in-process push provider for local demos and tests.
 * Token rules (case-insensitive prefix):
 * invalid... -> permanent failure, retry... -> fails once then succeeds, flaky... -> always retryable,
 * accepted... or offline... -> accepted without receipt, ratelimit... -> rate limited, else delivered.
 */
@Component
public class SimulatedPushSender implements ChannelSender {

    @Override
    public Channel channel() {
        return Channel.PUSH;
    }

    @Override
    public SendResult send(SendCommand command) {
        String token = command.destination().toLowerCase(Locale.ROOT);
        if (token.startsWith("invalid")) {
            return SendResult.permanentFailure("PUSH_TOKEN_INVALID", "Simulated provider: device token is not registered");
        }
        if (token.startsWith("retry")) {
            return command.attemptNumber() == 1
                    ? SendResult.retryableFailure("PUSH_PROVIDER_UNAVAILABLE", "Simulated provider: temporary push outage")
                    : SendResult.delivered(newId());
        }
        if (token.startsWith("flaky")) {
            return SendResult.retryableFailure("PUSH_PROVIDER_UNAVAILABLE", "Simulated provider: persistent push outage");
        }
        if (token.startsWith("ratelimit")) {
            return SendResult.rateLimited("PUSH_RATE_LIMITED", "Simulated provider: push rate limit exceeded", Duration.ofSeconds(2));
        }
        if (token.startsWith("accepted") || token.startsWith("offline")) {
            return SendResult.accepted(newId());
        }
        return SendResult.delivered(newId());
    }

    private String newId() {
        return "sim-push-" + UUID.randomUUID();
    }
}
