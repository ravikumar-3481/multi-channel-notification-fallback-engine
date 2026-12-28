package io.github.notificationengine.service;

import io.github.notificationengine.api.ApiException;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.Recipient;
import io.github.notificationengine.repository.RecipientRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@Service
public class RecipientService {

    private final RecipientRepository recipientRepository;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public RecipientService(RecipientRepository recipientRepository, Clock clock, TransactionTemplate txTemplate) {
        this.recipientRepository = recipientRepository;
        this.clock = clock;
        this.txTemplate = txTemplate;
    }

    public record UpsertRecipient(
            String name,
            String email,
            String phone,
            String pushToken,
            String timezone,
            String locale,
            LocalTime quietHoursStart,
            LocalTime quietHoursEnd,
            Set<Channel> optedOutChannels
    ) {
    }

    public Recipient upsert(String id, UpsertRecipient command) {
        validateId(id);
        if (command.name() == null || command.name().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RECIPIENT", "name is required");
        }
        String timezone = command.timezone() == null || command.timezone().isBlank()
                ? "UTC" : command.timezone().trim();
        try {
            ZoneId.of(timezone);
        } catch (DateTimeException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TIMEZONE", "Unknown timezone: " + timezone);
        }
        if ((command.quietHoursStart() == null) != (command.quietHoursEnd() == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_QUIET_HOURS",
                    "quietHoursStart and quietHoursEnd must both be provided or both be null");
        }
        if (command.quietHoursStart() != null && command.quietHoursStart().equals(command.quietHoursEnd())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_QUIET_HOURS",
                    "quietHoursStart and quietHoursEnd must differ (leave both null to disable quiet hours)");
        }

        Set<Channel> optedOut = command.optedOutChannels() == null || command.optedOutChannels().isEmpty()
                ? EnumSet.noneOf(Channel.class) : EnumSet.copyOf(command.optedOutChannels());
        String locale = command.locale() == null || command.locale().isBlank() ? "en" : command.locale().trim();
        Instant now = clock.instant();

        try {
            return txTemplate.execute(tx -> {
                Recipient existing = recipientRepository.findById(id).orElse(null);
                Instant createdAt = existing == null ? now : existing.createdAt();
                Recipient recipient = buildRecipient(id, command, optedOut, timezone, locale, createdAt, now);
                if (existing == null) {
                    recipientRepository.insert(recipient);
                } else {
                    recipientRepository.update(recipient);
                }
                return recipient;
            });
        } catch (DataIntegrityViolationException ex) {
            // Concurrent first-time PUT for the same recipient id: update the winner's row cleanly
            // in a fresh transaction (important on PostgreSQL, where the failed tx is aborted).
            return txTemplate.execute(tx -> {
                Recipient existing = recipientRepository.findById(id).orElseThrow(() -> ex);
                Recipient recipient = buildRecipient(id, command, optedOut, timezone, locale, existing.createdAt(), now);
                recipientRepository.update(recipient);
                return recipient;
            });
        }
    }

    private static Recipient buildRecipient(String id, UpsertRecipient command, Set<Channel> optedOut,
                                            String timezone, String locale, Instant createdAt, Instant now) {
        return new Recipient(
                id,
                command.name().trim(),
                normalize(command.email()),
                optedOut.contains(Channel.EMAIL),
                normalize(command.phone()),
                optedOut.contains(Channel.SMS),
                normalize(command.pushToken()),
                optedOut.contains(Channel.PUSH),
                timezone,
                locale,
                command.quietHoursStart(),
                command.quietHoursEnd(),
                createdAt,
                now
        );
    }

    @Transactional(readOnly = true)
    public Recipient get(String id) {
        return recipientRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RECIPIENT_NOT_FOUND",
                        "Recipient not found: " + id));
    }

    @Transactional(readOnly = true)
    public List<Recipient> list() {
        return recipientRepository.findAll();
    }

    private static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RECIPIENT_ID",
                    "Recipient id must be 1-64 characters of letters, digits, '.', '_' or '-'");
        }
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
