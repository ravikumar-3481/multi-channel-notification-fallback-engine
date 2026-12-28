package io.github.notificationengine.util;

import io.github.notificationengine.domain.Channel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DestinationMaskerTest {

    @Test
    void masksEmailKeepingFirstCharacterAndDomain() {
        assertThat(DestinationMasker.mask(Channel.EMAIL, "asha.verma@example.com")).isEqualTo("a***@example.com");
        assertThat(DestinationMasker.mask(Channel.EMAIL, "x@y.io")).isEqualTo("x***@y.io");
    }

    @Test
    void masksSmsAndPushKeepingLastFourCharacters() {
        assertThat(DestinationMasker.mask(Channel.SMS, "+919876543210")).isEqualTo("***3210");
        assertThat(DestinationMasker.mask(Channel.PUSH, "device-token-1")).isEqualTo("***en-1");
    }

    @Test
    void handlesShortBlankAndMalformedDestinations() {
        assertThat(DestinationMasker.mask(Channel.SMS, "1234")).isEqualTo("***");
        assertThat(DestinationMasker.mask(Channel.PUSH, "   ")).isEqualTo("***");
        assertThat(DestinationMasker.mask(Channel.EMAIL, null)).isEqualTo("***");
        assertThat(DestinationMasker.mask(Channel.EMAIL, "not-an-email")).isEqualTo("***mail");
    }

    @Test
    void textUtilsTruncatesWithEllipsis() {
        assertThat(TextUtils.hasText(" x ")).isTrue();
        assertThat(TextUtils.hasText("  ")).isFalse();
        assertThat(TextUtils.hasText(null)).isFalse();
        assertThat(TextUtils.truncate("abcdefghij", 7)).isEqualTo("abcd...");
        assertThat(TextUtils.truncate("short", 10)).isEqualTo("short");
        assertThat(TextUtils.truncate(null, 5)).isNull();
    }
}
