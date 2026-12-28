package io.github.notificationengine.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class QuietHoursCalculatorTest {

    private final QuietHoursCalculator calculator = new QuietHoursCalculator();
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Test
    void returnsEmptyOutsideTheWindow() {
        Instant now = Instant.parse("2026-01-15T04:00:00Z"); // 09:30 IST
        assertThat(calculator.activeWindowEnd(now, IST, LocalTime.of(22, 0), LocalTime.of(8, 0))).isEmpty();
    }

    @Test
    void computesSameDayWindowEnd() {
        Instant now = Instant.parse("2026-01-15T11:00:00Z"); // 16:30 IST
        assertThat(calculator.activeWindowEnd(now, IST, LocalTime.of(13, 0), LocalTime.of(17, 0)))
                .contains(Instant.parse("2026-01-15T11:30:00Z")); // 17:00 IST
    }

    @Test
    void treatsWindowStartAsInclusiveAndEndAsExclusive() {
        LocalTime start = LocalTime.of(13, 0);
        LocalTime end = LocalTime.of(17, 0);

        assertThat(calculator.activeWindowEnd(Instant.parse("2026-01-15T07:30:00Z"), IST, start, end))
                .contains(Instant.parse("2026-01-15T11:30:00Z")); // exactly 13:00 IST
        assertThat(calculator.activeWindowEnd(Instant.parse("2026-01-15T11:30:00Z"), IST, start, end))
                .isEmpty(); // exactly 17:00 IST
    }

    @Test
    void handlesEveningPartOfOvernightWindowEndingNextDay() {
        Instant now = Instant.parse("2026-01-15T18:00:00Z"); // 23:30 IST on Jan 15
        assertThat(calculator.activeWindowEnd(now, IST, LocalTime.of(22, 0), LocalTime.of(8, 0)))
                .contains(Instant.parse("2026-01-16T02:30:00Z")); // 08:00 IST on Jan 16
    }

    @Test
    void handlesEarlyMorningPartOfOvernightWindowEndingSameDay() {
        Instant now = Instant.parse("2026-01-16T01:00:00Z"); // 06:30 IST on Jan 16
        assertThat(calculator.activeWindowEnd(now, IST, LocalTime.of(22, 0), LocalTime.of(8, 0)))
                .contains(Instant.parse("2026-01-16T02:30:00Z")); // 08:00 IST on Jan 16
    }

    @Test
    void handlesExactBoundariesOfOvernightWindow() {
        LocalTime start = LocalTime.of(22, 0);
        LocalTime end = LocalTime.of(8, 0);

        assertThat(calculator.activeWindowEnd(Instant.parse("2026-01-15T16:30:00Z"), IST, start, end))
                .contains(Instant.parse("2026-01-16T02:30:00Z")); // 22:00 IST exactly -> active
        assertThat(calculator.activeWindowEnd(Instant.parse("2026-01-16T02:30:00Z"), IST, start, end))
                .isEmpty(); // 08:00 IST exactly -> inactive
    }

    @Test
    void convertsRecipientTimezoneCorrectly() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2026-01-15T23:30:00-05:00 == 2026-01-16T04:30:00Z
        Instant lateEveningInNewYork = Instant.parse("2026-01-16T04:30:00Z");
        assertThat(calculator.activeWindowEnd(lateEveningInNewYork, newYork,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .contains(Instant.parse("2026-01-16T12:00:00Z")); // 07:00 EST next morning

        // The same instant is 23:30 UTC, so the UTC recipient is also inside 22:00-07:00.
        assertThat(calculator.activeWindowEnd(lateEveningInNewYork, ZoneId.of("UTC"),
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .contains(Instant.parse("2026-01-16T07:00:00Z"));

        // 2026-01-15T23:30:00Z is 18:30 EST, which is outside the New York window but inside the UTC one.
        Instant eveningInUtc = Instant.parse("2026-01-15T23:30:00Z");
        assertThat(calculator.activeWindowEnd(eveningInUtc, newYork,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEmpty();
        assertThat(calculator.activeWindowEnd(eveningInUtc, ZoneId.of("UTC"),
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .contains(Instant.parse("2026-01-16T07:00:00Z"));
    }

    @Test
    void handlesDstSpringForwardInsideOvernightWindow() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2026-03-08 is the US spring-forward date: clocks jump from 02:00 EST to 03:00 EDT.
        Instant now = Instant.parse("2026-03-08T06:30:00Z"); // 01:30 EST
        Instant end = calculator.activeWindowEnd(now, newYork, LocalTime.of(22, 0), LocalTime.of(8, 0))
                .orElseThrow();
        // 08:00 local on 2026-03-08 is EDT (UTC-4), i.e. 12:00Z, not 13:00Z.
        assertThat(end).isEqualTo(Instant.parse("2026-03-08T12:00:00Z"));
    }

    @Test
    void handlesDstFallBackOverlapWithoutJumpingNextDay() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2026-11-01 is the US fall-back date: 01:00-01:59 occurs twice (EDT then EST).
        // 06:15Z is 01:15 EST (second occurrence); quiet window 00:00-01:30 must end at 01:30 EST (06:30Z).
        Instant now = Instant.parse("2026-11-01T06:15:00Z");
        Instant end = calculator.activeWindowEnd(now, newYork, LocalTime.of(0, 0), LocalTime.of(1, 30))
                .orElseThrow();
        assertThat(end).isEqualTo(Instant.parse("2026-11-01T06:30:00Z"));
    }

    @Test
    void disabledWhenWindowMissingOrZeroLength() {
        Instant now = Instant.parse("2026-01-15T18:00:00Z");
        assertThat(calculator.activeWindowEnd(now, IST, null, LocalTime.of(8, 0))).isEmpty();
        assertThat(calculator.activeWindowEnd(now, IST, LocalTime.of(22, 0), null)).isEmpty();
        assertThat(calculator.activeWindowEnd(now, IST, LocalTime.of(22, 0), LocalTime.of(22, 0))).isEmpty();
    }
}
