package io.github.notificationengine.channel.simulated;

import io.github.notificationengine.channel.ChannelSender;
import io.github.notificationengine.channel.SendCommand;
import io.github.notificationengine.channel.SendResult;
import io.github.notificationengine.domain.Channel;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Deterministic in-process SMS provider for local demos and tests.
 * Phone rules: ending 0000 -> permanent failure, ending 0001 -> fails once then succeeds,
 * ending 0002 -> always retryable, starting +1999 -> accepted without receipt,
 * starting +1888 -> rate limited, else delivered.
 */
@Component
public class SimulatedSmsSender implements ChannelSender {

    @Override
    public Channel channel() {
        return Channel.SMS;
    }

    @Override
    public SendResult send(SendCommand command) {
        String phone = command.destination();
        if (phone.endsWith("0000")) {
            return SendResult.permanentFailure("SMS_UNROUTABLE", "Simulated provider: phone number cannot receive SMS");
        }
        if (phone.endsWith("0001")) {
            return command.attemptNumber() == 1
                    ? SendResult.retryableFailure("SMS_TEMPORARILY_UNAVAILABLE", "Simulated provider: temporary SMS outage")
                    : SendResult.delivered(newId());
        }
        if (phone.endsWith("0002")) {
            return SendResult.retryableFailure("SMS_TEMPORARILY_UNAVAILABLE", "Simulated provider: persistent SMS outage");
        }
        if (phone.startsWith("+1888")) {
            return SendResult.rateLimited("SMS_RATE_LIMITED", "Simulated provider: SMS rate limit exceeded", Duration.ofSeconds(2));
        }
        if (phone.startsWith("+1999")) {
            return SendResult.accepted(newId());
        }
        return SendResult.delivered(newId());
    }

    private String newId() {
        return "sim-sms-" + UUID.randomUUID();
    }
}
