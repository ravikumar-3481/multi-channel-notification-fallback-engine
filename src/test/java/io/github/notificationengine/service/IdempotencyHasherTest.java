package io.github.notificationengine.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.notificationengine.domain.Priority;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyHasherTest {

    private final IdempotencyHasher hasher = new IdempotencyHasher(new ObjectMapper());

    private IdempotencyHasher.Fingerprint fingerprint(Map<String, String> variables, String policyKey,
                                                      Priority priority, Instant scheduledAt) {
        return new IdempotencyHasher.Fingerprint("r1", "order-shipped", policyKey, priority, variables,
                scheduledAt, null);
    }

    @Test
    void isStableAcrossMapIterationOrder() {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("name", "Asha");
        first.put("orderId", "ORD-1");
        Map<String, String> second = new LinkedHashMap<>();
        second.put("orderId", "ORD-1");
        second.put("name", "Asha");

        String hash1 = hasher.hash(fingerprint(first, null, null, null));
        String hash2 = hasher.hash(fingerprint(second, null, null, null));

        assertThat(hash1).hasSize(64).isEqualTo(hash2);
    }

    @Test
    void changesWhenAnySemanticFieldChanges() {
        Map<String, String> base = Map.of("name", "Asha", "orderId", "ORD-1");
        String original = hasher.hash(fingerprint(base, null, null, null));

        assertThat(hasher.hash(fingerprint(Map.of("name", "Asha", "orderId", "ORD-2"), null, null, null)))
                .isNotEqualTo(original);
        assertThat(hasher.hash(fingerprint(base, "ENGAGEMENT", null, null))).isNotEqualTo(original);
        assertThat(hasher.hash(fingerprint(base, null, Priority.HIGH, null))).isNotEqualTo(original);
        assertThat(hasher.hash(fingerprint(base, null, null, Instant.parse("2026-01-16T10:00:00Z"))))
                .isNotEqualTo(original);
        assertThat(hasher.hash(new IdempotencyHasher.Fingerprint("r2", "order-shipped", null, null, base, null, null)))
                .isNotEqualTo(original);
        assertThat(hasher.hash(new IdempotencyHasher.Fingerprint("r1", "otp-code", null, null, base, null, null)))
                .isNotEqualTo(original);
    }

    @Test
    void normalizesNullVariablesAndImplicitPolicyKeyDistinctFromExplicit() {
        assertThat(hasher.hash(fingerprint(null, null, null, null)))
                .isEqualTo(hasher.hash(fingerprint(Map.of(), null, null, null)))
                .isNotEqualTo(hasher.hash(fingerprint(Map.of(), "TRANSACTIONAL", null, null)));
    }
}
