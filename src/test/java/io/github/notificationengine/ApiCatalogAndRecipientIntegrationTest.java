package io.github.notificationengine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApiCatalogAndRecipientIntegrationTest extends IntegrationTestBase {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void recipientEndpointsManageContactDetailsConsentAndQuietHours() throws Exception {
        String createBody = """
                {
                  "name": "Meera Nair",
                  "email": "meera@example.com",
                  "phone": "+15557654321",
                  "pushToken": "push-token-meera",
                  "timezone": "Asia/Kolkata",
                  "locale": "en-IN",
                  "quietHoursStart": "22:00",
                  "quietHoursEnd": "08:00",
                  "optedOutChannels": ["SMS"]
                }
                """;
        mockMvc.perform(put("/api/v1/recipients/rec-1").contentType(MediaType.APPLICATION_JSON).content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("rec-1"))
                .andExpect(jsonPath("$.name").value("Meera Nair"))
                .andExpect(jsonPath("$.email").value("meera@example.com"))
                .andExpect(jsonPath("$.phone").value("+15557654321"))
                .andExpect(jsonPath("$.pushToken").value("push-token-meera"))
                .andExpect(jsonPath("$.timezone").value("Asia/Kolkata"))
                .andExpect(jsonPath("$.locale").value("en-IN"))
                .andExpect(jsonPath("$.quietHoursStart").value(startsWith("22:00")))
                .andExpect(jsonPath("$.quietHoursEnd").value(startsWith("08:00")))
                .andExpect(jsonPath("$.optedOutChannels", containsInAnyOrder("SMS")))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.updatedAt").isNotEmpty());

        mockMvc.perform(get("/api/v1/recipients/rec-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.optedOutChannels", containsInAnyOrder("SMS")));
        mockMvc.perform(get("/api/v1/recipients"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value("rec-1"));

        // Upsert replaces state: consent is restored and quiet hours are removed.
        String updateBody = """
                {
                  "name": "Meera N.",
                  "email": "meera@example.com",
                  "phone": "+15557654321",
                  "pushToken": "push-token-meera-2",
                  "timezone": "UTC",
                  "optedOutChannels": ["EMAIL", "PUSH"]
                }
                """;
        MvcResult updated = mockMvc.perform(put("/api/v1/recipients/rec-1")
                        .contentType(MediaType.APPLICATION_JSON).content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Meera N."))
                .andExpect(jsonPath("$.timezone").value("UTC"))
                .andExpect(jsonPath("$.pushToken").value("push-token-meera-2"))
                .andExpect(jsonPath("$.locale").value("en"))
                .andExpect(jsonPath("$.quietHoursStart").doesNotExist())
                .andExpect(jsonPath("$.optedOutChannels", containsInAnyOrder("EMAIL", "PUSH")))
                .andReturn();
        JsonNode node = objectMapper.readTree(updated.getResponse().getContentAsString());
        assertThat(node.get("createdAt").asText()).isEqualTo("2026-01-15T10:00:00Z");
        assertThat(node.get("updatedAt").asText()).isEqualTo("2026-01-15T10:00:00Z");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM recipients", Integer.class)).isEqualTo(1);
    }

    @Test
    void recipientEndpointRejectsInvalidInput() throws Exception {
        mockMvc.perform(put("/api/v1/recipients/bad-tz").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\",\"timezone\":\"Mars/Olympus\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TIMEZONE"));

        mockMvc.perform(put("/api/v1/recipients/half-quiet").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\",\"quietHoursStart\":\"22:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_QUIET_HOURS"));

        mockMvc.perform(put("/api/v1/recipients/equal-quiet").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\",\"quietHoursStart\":\"22:00\",\"quietHoursEnd\":\"22:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_QUIET_HOURS"));

        mockMvc.perform(put("/api/v1/recipients/bad-email").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\",\"email\":\"not-an-email\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.email").exists());

        mockMvc.perform(put("/api/v1/recipients/no-name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"x@example.com\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.name").exists());

        mockMvc.perform(put("/api/v1/recipients/bad$id").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_RECIPIENT_ID"));

        mockMvc.perform(put("/api/v1/recipients/bad-time").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\",\"quietHoursStart\":\"25:00\",\"quietHoursEnd\":\"08:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(get("/api/v1/recipients/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECIPIENT_NOT_FOUND"));

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM recipients", Integer.class)).isZero();
    }

    @Test
    void catalogEndpointsExposeSeededPoliciesAndTemplates() throws Exception {
        MvcResult policiesResult = mockMvc.perform(get("/api/v1/policies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andReturn();
        JsonNode policies = objectMapper.readTree(policiesResult.getResponse().getContentAsString());
        JsonNode transactional = find(policies, "policyKey", "TRANSACTIONAL");
        assertThat(transactional).isNotNull();
        assertThat(transactional.get("version").asInt()).isEqualTo(1);
        assertThat(transactional.get("steps")).hasSize(3);
        assertThat(transactional.get("steps").get(0).get("channel").asText()).isEqualTo("PUSH");
        assertThat(transactional.get("steps").get(0).get("maxAttempts").asInt()).isEqualTo(1);
        assertThat(transactional.get("steps").get(0).get("retryDelaySeconds").asInt()).isEqualTo(5);
        assertThat(transactional.get("steps").get(0).get("backoffMultiplier").asDouble()).isEqualTo(2.0);
        assertThat(transactional.get("steps").get(0).get("confirmationTimeoutSeconds").asInt()).isEqualTo(15);
        assertThat(transactional.get("steps").get(1).get("channel").asText()).isEqualTo("SMS");
        assertThat(transactional.get("steps").get(1).get("maxAttempts").asInt()).isEqualTo(2);
        assertThat(transactional.get("steps").get(2).get("channel").asText()).isEqualTo("EMAIL");

        JsonNode security = find(policies, "policyKey", "CRITICAL_SECURITY");
        assertThat(security.get("steps").get(0).get("channel").asText()).isEqualTo("SMS");
        JsonNode engagement = find(policies, "policyKey", "ENGAGEMENT");
        assertThat(engagement.get("steps")).hasSize(2);
        assertThat(engagement.get("steps").get(0).get("channel").asText()).isEqualTo("EMAIL");

        mockMvc.perform(get("/api/v1/policies/CRITICAL_SECURITY"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policyKey").value("CRITICAL_SECURITY"))
                .andExpect(jsonPath("$.description").value(org.hamcrest.Matchers.containsString("quiet hours")));
        mockMvc.perform(get("/api/v1/policies/UNKNOWN"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("POLICY_NOT_FOUND"));

        MvcResult templatesResult = mockMvc.perform(get("/api/v1/templates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4))
                .andReturn();
        JsonNode templates = objectMapper.readTree(templatesResult.getResponse().getContentAsString());
        JsonNode otp = find(templates, "templateKey", "otp-code");
        assertThat(otp).isNotNull();
        assertThat(otp.get("defaultPolicyKey").asText()).isEqualTo("CRITICAL_SECURITY");
        assertThat(otp.get("defaultPriority").asText()).isEqualTo("CRITICAL");
        assertThat(otp.get("expirySeconds").asInt()).isEqualTo(300);
        assertThat(otp.get("variants").get("SMS").get("body").asText()).contains("{{code}}");
        assertThat(otp.get("variants").get("EMAIL").get("subject").asText()).contains("{{purpose}}");
        assertThat(otp.get("variants").get("PUSH").get("title").asText()).contains("{{purpose}}");

        JsonNode digest = find(templates, "templateKey", "weekly-digest");
        assertThat(digest.get("variants").has("SMS")).isFalse();
        assertThat(digest.get("variants").has("EMAIL")).isTrue();
        assertThat(digest.get("variants").has("PUSH")).isTrue();

        mockMvc.perform(get("/api/v1/templates/otp-code"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.templateKey").value("otp-code"))
                .andExpect(jsonPath("$.variants.SMS.body").value(org.hamcrest.Matchers.containsString("{{code}}")));
        mockMvc.perform(get("/api/v1/templates/unknown"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TEMPLATE_NOT_FOUND"));

        mockMvc.perform(get("/api/v1/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.PUSH").value("CLOSED"))
                .andExpect(jsonPath("$.SMS").value("CLOSED"))
                .andExpect(jsonPath("$.EMAIL").value("CLOSED"));
    }

    @Test
    void actuatorAndOpenApiEndpointsAreAvailable() throws Exception {
        recipient("ops-user", "ops@example.com", "+15551234567", "device-ops");
        Notification created = create("ops-1", "ops-user", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        assertThat(notificationService.getDetail(created.getId()).notification().getWinningChannel()).isNotNull();

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.db.status").value("UP"));

        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("notifications_intake_total")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("notifications_completed_total")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("notifications_attempt_duration_seconds_count")));

        mockMvc.perform(get("/actuator/metrics/notifications.intake"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("notifications.intake"));

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/notifications'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/notifications/{id}/cancel'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/receipts/{channel}'].post").exists());
    }

    @Test
    void concurrentRecipientUpsertsForNewIdConvergeWithoutErrors() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<io.github.notificationengine.domain.Recipient>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return recipientService.upsert("race-rec", new io.github.notificationengine.service.RecipientService.UpsertRecipient(
                            "User " + idx, "user" + idx + "@example.com", null, null, "UTC", "en", null, null, Set.of()));
                }));
            }
            start.countDown();
            for (Future<io.github.notificationengine.domain.Recipient> future : futures) {
                assertThat(future.get(15, TimeUnit.SECONDS).id()).isEqualTo("race-rec");
            }
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM recipients WHERE id = 'race-rec'", Integer.class)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        for (JsonNode item : array) {
            if (value.equals(item.path(field).asText())) {
                return item;
            }
        }
        return null;
    }
}
