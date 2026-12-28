package io.github.notificationengine.channel.simulated;

import io.github.notificationengine.channel.ChannelSender;
import io.github.notificationengine.channel.SendCommand;
import io.github.notificationengine.channel.SendResult;
import io.github.notificationengine.domain.Channel;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.UUID;

/**
 * Deterministic in-process email provider for local demos and tests.
 * Local-part rules (case-insensitive prefix): bounce* -> permanent failure,
 * retry* -> fails once then succeeds, flaky* -> always retryable,
 * accepted* -> accepted without receipt, else delivered.
 */
@Component
public class SimulatedEmailSender implements ChannelSender {

    @Override
    public Channel channel() {
        return Channel.EMAIL;
    }

    @Override
    public SendResult send(SendCommand command) {
        String destination = command.destination();
        int at = destination.indexOf('@');
        String localPart = (at > 0 ? destination.substring(0, at) : destination).toLowerCase(Locale.ROOT);
        if (localPart.startsWith("bounce")) {
            return SendResult.permanentFailure("MAILBOX_BOUNCED", "Simulated provider: recipient mailbox rejected the message");
        }
        if (localPart.startsWith("retry")) {
            return command.attemptNumber() == 1
                    ? SendResult.retryableFailure("EMAIL_PROVIDER_UNAVAILABLE", "Simulated provider: temporary email outage")
                    : SendResult.delivered(newId());
        }
        if (localPart.startsWith("flaky")) {
            return SendResult.retryableFailure("EMAIL_PROVIDER_UNAVAILABLE", "Simulated provider: persistent email outage");
        }
        if (localPart.startsWith("accepted")) {
            return SendResult.accepted(newId());
        }
        return SendResult.delivered(newId());
    }

    private String newId() {
        return "sim-email-" + UUID.randomUUID();
    }
}
