package io.github.notificationengine.service;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

/**
 * Computes whether an instant falls inside a recipient's local quiet-hours window and, if so,
 * the instant at which that window ends. Supports windows that cross midnight.
 */
@Component
public class QuietHoursCalculator {

    /**
     * @return the instant quiet hours end when {@code now} is inside the window, otherwise empty.
     *         A null start/end or start == end means quiet hours are disabled.
     */
    public Optional<Instant> activeWindowEnd(Instant now, ZoneId zone, LocalTime start, LocalTime end) {
        if (start == null || end == null || start.equals(end)) {
            return Optional.empty();
        }
        ZonedDateTime localNow = now.atZone(zone);
        LocalTime localTime = localNow.toLocalTime();

        boolean active;
        if (start.isBefore(end)) {
            active = !localTime.isBefore(start) && localTime.isBefore(end);
        } else {
            // Window crosses midnight, e.g. 22:00 -> 08:00.
            active = !localTime.isBefore(start) || localTime.isBefore(end);
        }
        if (!active) {
            return Optional.empty();
        }

        LocalDate endDate;
        if (start.isBefore(end)) {
            // Same-day window; the end time is still ahead today.
            endDate = localNow.toLocalDate();
        } else if (localTime.isBefore(end)) {
            // Early morning part of a cross-midnight window; ends today.
            endDate = localNow.toLocalDate();
        } else {
            // Evening part of a cross-midnight window; ends tomorrow.
            endDate = localNow.toLocalDate().plusDays(1);
        }

        ZonedDateTime endDateTime = ZonedDateTime.of(endDate, end, zone);
        Instant endInstant = endDateTime.toInstant();
        if (!endInstant.isAfter(now)) {
            // Handle DST fall-back overlap where the local end time occurs twice on the same date.
            Instant laterOverlap = endDateTime.withLaterOffsetAtOverlap().toInstant();
            endInstant = laterOverlap.isAfter(now)
                    ? laterOverlap
                    : ZonedDateTime.of(endDate.plusDays(1), end, zone).toInstant();
        }
        return Optional.of(endInstant);
    }
}
