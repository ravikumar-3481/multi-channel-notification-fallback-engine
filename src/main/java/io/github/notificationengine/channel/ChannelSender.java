package io.github.notificationengine.channel;

import io.github.notificationengine.domain.Channel;

/**
 * SPI for provider integrations. Adapters should translate provider responses into a
 * {@link SendResult}; throwing is reserved for unexpected transport failures and is treated as
 * retryable by the gateway.
 */
public interface ChannelSender {

    Channel channel();

    SendResult send(SendCommand command);
}
