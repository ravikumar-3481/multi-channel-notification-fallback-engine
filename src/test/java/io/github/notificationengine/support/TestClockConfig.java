package io.github.notificationengine.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Instant;
import java.time.ZoneOffset;

@TestConfiguration
public class TestClockConfig {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-01-15T10:00:00Z");

    @Bean
    @Primary
    public MutableClock mutableClock() {
        return new MutableClock(DEFAULT_NOW, ZoneOffset.UTC);
    }
}
