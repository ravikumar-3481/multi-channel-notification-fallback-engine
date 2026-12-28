package io.github.notificationengine.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.notificationengine.domain.Priority;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Produces a deterministic SHA-256 fingerprint of an intake request. It is stored alongside the
 * idempotency key so a retry with the same key but a different payload can be rejected.
 */
@Component
public class IdempotencyHasher {

    private final ObjectMapper objectMapper;

    public IdempotencyHasher(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record Fingerprint(
            String recipientId,
            String templateKey,
            String policyKey,
            Priority priority,
            Map<String, String> variables,
            Instant scheduledAt,
            Instant expiresAt
    ) {
    }

    public String hash(Fingerprint fingerprint) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("version", 1);
        canonical.put("recipientId", fingerprint.recipientId());
        canonical.put("templateKey", fingerprint.templateKey());
        canonical.put("policyKey", fingerprint.policyKey());
        canonical.put("priority", fingerprint.priority() == null ? null : fingerprint.priority().name());
        canonical.put("variables", new TreeMap<>(fingerprint.variables() == null ? Map.of() : fingerprint.variables()));
        canonical.put("scheduledAt", fingerprint.scheduledAt() == null ? null : fingerprint.scheduledAt().toString());
        canonical.put("expiresAt", fingerprint.expiresAt() == null ? null : fingerprint.expiresAt().toString());
        try {
            byte[] json = objectMapper.writeValueAsString(canonical).getBytes(StandardCharsets.UTF_8);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(json));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to compute request fingerprint", e);
        }
    }
}
