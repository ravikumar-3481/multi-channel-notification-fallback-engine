package io.github.notificationengine.channel.simulated;

import io.github.notificationengine.channel.SendCommand;
import io.github.notificationengine.channel.SendResult;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.MessageContent;
import io.github.notificationengine.domain.SendOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SimulatedSendersTest {

    private final SimulatedPushSender push = new SimulatedPushSender();
    private final SimulatedSmsSender sms = new SimulatedSmsSender();
    private final SimulatedEmailSender email = new SimulatedEmailSender();

    private SendCommand command(Channel channel, String destination, int attemptNumber) {
        return new SendCommand("n1", "a" + attemptNumber, "n1:s0:a" + attemptNumber, 0, attemptNumber,
                "r1", channel, destination, new MessageContent("subject", "title", "body"));
    }

    @Test
    void pushSenderIsDeterministicForEveryRule() {
        assertFailure(push.send(command(Channel.PUSH, "invalid-token", 1)), SendOutcome.PERMANENT_FAILURE, "PUSH_TOKEN_INVALID");
        assertThat(push.send(command(Channel.PUSH, "invalid-token", 2)).outcome())
                .isEqualTo(SendOutcome.PERMANENT_FAILURE);

        assertFailure(push.send(command(Channel.PUSH, "retry-token", 1)), SendOutcome.RETRYABLE_FAILURE, "PUSH_PROVIDER_UNAVAILABLE");
        SendResult retried = push.send(command(Channel.PUSH, "retry-token", 2));
        assertThat(retried.outcome()).isEqualTo(SendOutcome.DELIVERED);
        assertThat(retried.providerMessageId()).startsWith("sim-push-");

        assertFailure(push.send(command(Channel.PUSH, "flaky-token", 1)), SendOutcome.RETRYABLE_FAILURE, "PUSH_PROVIDER_UNAVAILABLE");
        assertFailure(push.send(command(Channel.PUSH, "flaky-token", 5)), SendOutcome.RETRYABLE_FAILURE, "PUSH_PROVIDER_UNAVAILABLE");

        SendResult rateLimited = push.send(command(Channel.PUSH, "ratelimit-token", 1));
        assertFailure(rateLimited, SendOutcome.RATE_LIMITED, "PUSH_RATE_LIMITED");
        assertThat(rateLimited.retryAfter()).isEqualTo(Duration.ofSeconds(2));

        assertThat(push.send(command(Channel.PUSH, "accepted-device", 1)).outcome()).isEqualTo(SendOutcome.ACCEPTED);
        assertThat(push.send(command(Channel.PUSH, "offline-device", 1)).outcome()).isEqualTo(SendOutcome.ACCEPTED);

        SendResult delivered = push.send(command(Channel.PUSH, "regular-device", 1));
        assertThat(delivered.outcome()).isEqualTo(SendOutcome.DELIVERED);
        assertThat(delivered.providerMessageId()).startsWith("sim-push-");
    }

    @Test
    void smsSenderIsDeterministicForEveryRule() {
        assertFailure(sms.send(command(Channel.SMS, "+15550000000", 1)), SendOutcome.PERMANENT_FAILURE, "SMS_UNROUTABLE");

        assertFailure(sms.send(command(Channel.SMS, "+15550000001", 1)), SendOutcome.RETRYABLE_FAILURE, "SMS_TEMPORARILY_UNAVAILABLE");
        SendResult retried = sms.send(command(Channel.SMS, "+15550000001", 2));
        assertThat(retried.outcome()).isEqualTo(SendOutcome.DELIVERED);
        assertThat(retried.providerMessageId()).startsWith("sim-sms-");

        assertFailure(sms.send(command(Channel.SMS, "+15550000002", 1)), SendOutcome.RETRYABLE_FAILURE, "SMS_TEMPORARILY_UNAVAILABLE");
        assertFailure(sms.send(command(Channel.SMS, "+15550000002", 9)), SendOutcome.RETRYABLE_FAILURE, "SMS_TEMPORARILY_UNAVAILABLE");

        SendResult rateLimited = sms.send(command(Channel.SMS, "+18885551234", 1));
        assertFailure(rateLimited, SendOutcome.RATE_LIMITED, "SMS_RATE_LIMITED");
        assertThat(rateLimited.retryAfter()).isEqualTo(Duration.ofSeconds(2));

        assertThat(sms.send(command(Channel.SMS, "+19990001111", 1)).outcome()).isEqualTo(SendOutcome.ACCEPTED);
        assertThat(sms.send(command(Channel.SMS, "+15550001001", 1)).outcome()).isEqualTo(SendOutcome.DELIVERED);
    }

    @Test
    void emailSenderIsDeterministicForEveryRule() {
        assertFailure(email.send(command(Channel.EMAIL, "bounce@example.com", 1)), SendOutcome.PERMANENT_FAILURE, "MAILBOX_BOUNCED");

        assertFailure(email.send(command(Channel.EMAIL, "retry.user@example.com", 1)), SendOutcome.RETRYABLE_FAILURE, "EMAIL_PROVIDER_UNAVAILABLE");
        SendResult retried = email.send(command(Channel.EMAIL, "Retry.User@example.com", 2));
        assertThat(retried.outcome()).isEqualTo(SendOutcome.DELIVERED);
        assertThat(retried.providerMessageId()).startsWith("sim-email-");

        assertFailure(email.send(command(Channel.EMAIL, "flaky@example.com", 1)), SendOutcome.RETRYABLE_FAILURE, "EMAIL_PROVIDER_UNAVAILABLE");
        assertFailure(email.send(command(Channel.EMAIL, "flaky@example.com", 4)), SendOutcome.RETRYABLE_FAILURE, "EMAIL_PROVIDER_UNAVAILABLE");

        SendResult accepted = email.send(command(Channel.EMAIL, "accepted-user@example.com", 1));
        assertThat(accepted.outcome()).isEqualTo(SendOutcome.ACCEPTED);
        assertThat(accepted.providerMessageId()).startsWith("sim-email-");

        assertThat(email.send(command(Channel.EMAIL, "regular@example.com", 1)).outcome()).isEqualTo(SendOutcome.DELIVERED);
    }

    @ParameterizedTest
    @CsvSource({
            "PUSH, invalid-x, PERMANENT_FAILURE, PUSH_TOKEN_INVALID",
            "SMS, +15550000000, PERMANENT_FAILURE, SMS_UNROUTABLE",
            "EMAIL, bounce-me@example.com, PERMANENT_FAILURE, MAILBOX_BOUNCED"
    })
    void permanentFailuresNeverExposeProviderMessageIds(Channel channel, String destination,
                                                        SendOutcome outcome, String errorCode) {
        SimulatedSenderRouter router = new SimulatedSenderRouter(push, sms, email);
        SendResult result = router.send(command(channel, destination, 1));

        assertFailure(result, outcome, errorCode);
        assertThat(result.providerMessageId()).isNull();
        assertThat(result.errorMessage()).isNotBlank();
    }

    private static void assertFailure(SendResult result, SendOutcome outcome, String code) {
        assertThat(result.outcome()).isEqualTo(outcome);
        assertThat(result.errorCode()).isEqualTo(code);
        assertThat(result.errorMessage()).isNotBlank();
    }

    /** Tiny helper mirroring how the gateway dispatches to the right channel adapter. */
    private record SimulatedSenderRouter(SimulatedPushSender push, SimulatedSmsSender sms, SimulatedEmailSender email) {
        SendResult send(SendCommand command) {
            return switch (command.channel()) {
                case PUSH -> push.send(command);
                case SMS -> sms.send(command);
                case EMAIL -> email.send(command);
            };
        }
    }
}
