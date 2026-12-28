package io.github.notificationengine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.ReceiptStatus;
import io.github.notificationengine.service.NotificationService;
import io.github.notificationengine.service.ReceiptService;
import io.github.notificationengine.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApiIntegrationTest extends IntegrationTestBase {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    private MockHttpServletRequestBuilder notificationRequest(String idempotencyKey, String body) {
        MockHttpServletRequestBuilder builder = post("/api/v1/notifications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return builder;
    }

    private void createRecipientThroughApi(String id, String email, String phone, String pushToken) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "name", "API " + id, "email", email, "phone", phone, "pushToken", pushToken, "timezone", "UTC"));
        mockMvc.perform(put("/api/v1/recipients/{id}", id).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void notificationLifecycleThroughHttp() throws Exception {
        createRecipientThroughApi("api-user", "api@example.com", "+15551234567", "device-api");
        String orderBody = """
                {
                  "recipientId": "api-user",
                  "templateKey": "order-shipped",
                  "variables": {"name": "Asha", "orderId": "ORD-1001", "trackingUrl": "https://track.example/ORD-1001"}
                }
                """;

        MvcResult created = mockMvc.perform(notificationRequest("api-idem-1", orderBody))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.recipientId").value("api-user"))
                .andExpect(jsonPath("$.templateKey").value("order-shipped"))
                .andExpect(jsonPath("$.policyKey").value("TRANSACTIONAL"))
                .andExpect(jsonPath("$.policyVersion").value(1))
                .andExpect(jsonPath("$.priority").value("NORMAL"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.currentStepIndex").value(0))
                .andExpect(jsonPath("$.totalSteps").value(3))
                .andExpect(jsonPath("$.attemptsOnCurrentStep").value(0))
                .andExpect(jsonPath("$.nextRunAt").isNotEmpty())
                .andExpect(jsonPath("$.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.idempotencyKey").doesNotExist())
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asText();
        assertThat(created.getResponse().getHeader("Location")).endsWith("/api/v1/notifications/" + id);

        // Replaying the identical request returns 200 with the same notification and no duplicate.
        mockMvc.perform(notificationRequest("api-idem-1", orderBody))
                .andExpect(status().isOk())
                .andExpect(header().string("Location", org.hamcrest.Matchers.endsWith("/api/v1/notifications/" + id)))
                .andExpect(jsonPath("$.id").value(id));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isEqualTo(1);

        // Same key, different payload -> 409 problem details.
        String changedBody = orderBody.replace("ORD-1001", "ORD-9999");
        mockMvc.perform(notificationRequest("api-idem-1", changedBody))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
                .andExpect(jsonPath("$.detail").isNotEmpty());

        // Validation errors.
        String missingHeader = orderBody.replace("api-user", "api-user");
        mockMvc.perform(notificationRequest(null, missingHeader))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_HEADER"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("Idempotency-Key")));

        mockMvc.perform(notificationRequest("api-val-1",
                        "{\"recipientId\":\"\",\"templateKey\":\"order-shipped\",\"variables\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.recipientId").exists());

        mockMvc.perform(notificationRequest("api-malformed", "{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(notificationRequest("api-bad-enum", orderBody.replace("\"templateKey\"", "\"priority\":\"URGENT\",\"templateKey\"")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(notificationRequest("api-missing-vars", """
                        {"recipientId":"api-user","templateKey":"order-shipped","variables":{"orderId":"ORD-1"}}
                        """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("MISSING_TEMPLATE_VARIABLES"))
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.trackingUrl").exists());

        mockMvc.perform(notificationRequest("api-unknown-template", """
                        {"recipientId":"api-user","templateKey":"nope","variables":{}}
                        """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("TEMPLATE_NOT_FOUND"));

        mockMvc.perform(notificationRequest("api-priority", """
                        {"recipientId":"api-user","templateKey":"weekly-digest","priority":"HIGH",
                         "variables":{"name":"Asha","highlights":"3 updates","unsubscribeUrl":"https://example.com/u"}}
                        """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("PRIORITY_ESCALATION_NOT_ALLOWED"));

        // Only the first valid request was persisted; failed requests leave no rows behind.
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isEqualTo(1);

        // The worker processes the notification; detail then exposes the audit trail.
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        mockMvc.perform(get("/api/v1/notifications/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.winningChannel").value("PUSH"))
                .andExpect(jsonPath("$.completedAt").isNotEmpty())
                .andExpect(jsonPath("$.plan.length()").value(3))
                .andExpect(jsonPath("$.plan[0].channel").value("PUSH"))
                .andExpect(jsonPath("$.plan[0].maxAttempts").value(1))
                .andExpect(jsonPath("$.attempts.length()").value(1))
                .andExpect(jsonPath("$.attempts[0].status").value("DELIVERED"))
                .andExpect(jsonPath("$.attempts[0].attemptNumber").value(1))
                .andExpect(jsonPath("$.attempts[0].destinationMasked").value("***-api"))
                .andExpect(jsonPath("$.attempts[0].providerMessageId").value(org.hamcrest.Matchers.startsWith("sim-push-")))
                .andExpect(jsonPath("$.events.length()").value(4))
                .andExpect(jsonPath("$.events[0].type").value("NOTIFICATION_ACCEPTED"))
                .andExpect(jsonPath("$.events[1].type").value("ATTEMPT_STARTED"))
                .andExpect(jsonPath("$.events[2].type").value("ATTEMPT_DELIVERED"))
                .andExpect(jsonPath("$.events[3].type").value("NOTIFICATION_SUCCEEDED"));
    }

    @Test
    void detailResponseNeverLeaksOtpOrRawDestinations() throws Exception {
        recipient("api-otp", "asha@example.com", "+15551234567", "device-secret-token");
        Notification otp = create("api-otp-1", "api-otp", "otp-code", otpVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);

        MvcResult result = mockMvc.perform(get("/api/v1/notifications/{id}", otp.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.priority").value("CRITICAL"))
                .andExpect(jsonPath("$.winningChannel").value("SMS"))
                .andExpect(jsonPath("$.plan.length()").value(3))
                .andExpect(jsonPath("$.plan[0].channel").value("SMS"))
                .andExpect(jsonPath("$.plan[0].content").doesNotExist())
                .andExpect(jsonPath("$.attempts[0].channel").value("SMS"))
                .andExpect(jsonPath("$.attempts[0].status").value("DELIVERED"))
                .andExpect(jsonPath("$.attempts[0].destinationMasked").value("***4567"))
                .andReturn();

        String json = result.getResponse().getContentAsString();
        assertThat(json)
                .doesNotContain("482913")
                .doesNotContain("+15551234567")
                .doesNotContain("asha@example.com")
                .doesNotContain("device-secret-token");
    }

    @Test
    void listEndpointSupportsFiltersPaginationAndValidation() throws Exception {
        InstantHolder times = new InstantHolder(clock.instant());
        recipient("list-a", "a@example.com", "+15551234567", "device-a");
        recipient("list-b", "b@example.com", "+15551234567", "device-b");

        Notification a1 = create("list-1", "list-a", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        Notification a2 = create("list-2", "list-a", "order-shipped", orderShippedVariables(),
                null, null, times.now.plus(Duration.ofHours(1)), null);
        Notification b1 = create("list-3", "list-b", "order-shipped", orderShippedVariables(),
                null, null, times.now.plus(Duration.ofHours(2)), null);

        mockMvc.perform(get("/api/v1/notifications"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.limit").value(20))
                .andExpect(jsonPath("$.offset").value(0))
                .andExpect(jsonPath("$.items.length()").value(3));

        mockMvc.perform(get("/api/v1/notifications").param("recipientId", "list-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[*].recipientId", org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.is("list-a"))));

        mockMvc.perform(get("/api/v1/notifications")
                        .param("recipientId", "list-a").param("status", "SUCCEEDED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(a1.getId()));

        mockMvc.perform(get("/api/v1/notifications").param("status", "QUEUED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(2));

        mockMvc.perform(get("/api/v1/notifications")
                        .param("status", "QUEUED").param("limit", "1").param("offset", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.limit").value(1))
                .andExpect(jsonPath("$.offset").value(1))
                .andExpect(jsonPath("$.items.length()").value(1));

        mockMvc.perform(get("/api/v1/notifications").param("recipientId", "list-b").param("status", "QUEUED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(b1.getId()));

        mockMvc.perform(get("/api/v1/notifications").param("limit", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGE"));
        mockMvc.perform(get("/api/v1/notifications").param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGE"));
        mockMvc.perform(get("/api/v1/notifications").param("offset", "-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGE"));
        mockMvc.perform(get("/api/v1/notifications").param("status", "BOGUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void cancelEndpointIsIdempotentAndRejectsTerminalOrInFlightNotifications() throws Exception {
        recipient("cancel-r", "cancel@example.com", "+15551234567", "device-cancel");
        Notification queued = create("cancel-1", "cancel-r", "order-shipped", orderShippedVariables());

        mockMvc.perform(post("/api/v1/notifications/{id}/cancel", queued.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.failureCode").value("CANCELLED_BY_CLIENT"))
                .andExpect(jsonPath("$.completedAt").isNotEmpty())
                .andExpect(jsonPath("$.events.length()").value(2))
                .andExpect(jsonPath("$.events[1].type").value("NOTIFICATION_CANCELLED"));

        mockMvc.perform(post("/api/v1/notifications/{id}/cancel", queued.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.events.length()").value(2));

        Notification delivered = create("cancel-2", "cancel-r", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        mockMvc.perform(post("/api/v1/notifications/{id}/cancel", delivered.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CANNOT_CANCEL"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("SUCCEEDED")));

        // Simulate a live worker lease to verify cancellation is refused while a send is in flight.
        Notification locked = create("cancel-3", "cancel-r", "order-shipped", orderShippedVariables());
        Notification withLease = notificationRepository.findById(locked.getId()).orElseThrow();
        withLease.setLockedBy("worker-test:1");
        withLease.setLockedUntil(clock.instant().plusSeconds(10));
        notificationRepository.update(withLease);

        mockMvc.perform(post("/api/v1/notifications/{id}/cancel", locked.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTEMPT_IN_FLIGHT"));

        clock.advance(Duration.ofSeconds(11));
        mockMvc.perform(post("/api/v1/notifications/{id}/cancel", locked.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.lockedBy").doesNotExist());

        mockMvc.perform(post("/api/v1/notifications/{id}/cancel", "no-such-id"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/notifications/{id}", "no-such-id"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
    }

    @Test
    void receiptEndpointAppliesReceiptsIdempotentlyAndValidatesInput() throws Exception {
        recipient("receipt-r", "receipt@example.com", "+15551239876", "accepted-device");

        // 1. Push is accepted asynchronously, then a DELIVERED receipt completes the notification.
        Notification first = create("receipt-1", "receipt-r", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        NotificationService.NotificationDetail waiting = notificationService.getDetail(first.getId());
        assertThat(waiting.notification().getStatus()).isEqualTo(NotificationStatus.AWAITING_RECEIPT);
        String pushMessageId = waiting.attempts().get(0).getProviderMessageId();

        String deliveredBody = objectMapper.writeValueAsString(Map.of(
                "providerMessageId", pushMessageId, "status", "DELIVERED"));
        mockMvc.perform(post("/api/v1/receipts/PUSH").contentType(MediaType.APPLICATION_JSON).content(deliveredBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.channel").value("PUSH"))
                .andExpect(jsonPath("$.receiptStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.attemptStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.notificationId").value(first.getId()))
                .andExpect(jsonPath("$.notificationStatus").value("SUCCEEDED"))
                .andExpect(jsonPath("$.applied").value(true))
                .andExpect(jsonPath("$.notificationChanged").value(true))
                .andExpect(jsonPath("$.reason").value("DELIVERED"));

        mockMvc.perform(post("/api/v1/receipts/push").contentType(MediaType.APPLICATION_JSON).content(deliveredBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.channel").value("PUSH"))
                .andExpect(jsonPath("$.applied").value(false))
                .andExpect(jsonPath("$.notificationChanged").value(false))
                .andExpect(jsonPath("$.reason").value("ALREADY_DELIVERED"));

        // 2. A FAILED receipt immediately queues the next fallback step (SMS), which then delivers.
        Notification second = create("receipt-2", "receipt-r", "order-shipped", orderShippedVariables());
        assertThat(notificationProcessor.processDue()).isEqualTo(1);
        String secondMessageId = notificationService.getDetail(second.getId()).attempts().get(0).getProviderMessageId();

        String failedBody = objectMapper.writeValueAsString(Map.of(
                "providerMessageId", secondMessageId,
                "status", "FAILED",
                "errorCode", "PUSH_UNDELIVERABLE",
                "errorMessage", "Device rejected the push"));
        mockMvc.perform(post("/api/v1/receipts/PUSH").contentType(MediaType.APPLICATION_JSON).content(failedBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.receiptStatus").value("FAILED"))
                .andExpect(jsonPath("$.attemptStatus").value("FAILED"))
                .andExpect(jsonPath("$.notificationStatus").value("QUEUED"))
                .andExpect(jsonPath("$.applied").value(true))
                .andExpect(jsonPath("$.notificationChanged").value(true))
                .andExpect(jsonPath("$.reason").value("FALLBACK_SCHEDULED"));

        mockMvc.perform(post("/api/v1/receipts/PUSH").contentType(MediaType.APPLICATION_JSON).content(failedBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(false))
                .andExpect(jsonPath("$.reason").value("ALREADY_FAILED"));

        NotificationService.NotificationDetail afterFallback = drainUntilTerminal(second.getId());
        assertThat(afterFallback.notification().getStatus()).isEqualTo(NotificationStatus.SUCCEEDED);
        assertThat(afterFallback.notification().getWinningChannel()).isEqualTo(Channel.SMS);
        assertThat(afterFallback.attempts()).hasSize(2);

        // 3. Error handling.
        String unknownBody = objectMapper.writeValueAsString(Map.of(
                "providerMessageId", "sim-push-does-not-exist", "status", "DELIVERED"));
        mockMvc.perform(post("/api/v1/receipts/PUSH").contentType(MediaType.APPLICATION_JSON).content(unknownBody))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECEIPT_UNKNOWN_MESSAGE"));

        // Provider message ids are scoped to their channel.
        mockMvc.perform(post("/api/v1/receipts/SMS").contentType(MediaType.APPLICATION_JSON).content(deliveredBody))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECEIPT_UNKNOWN_MESSAGE"));

        mockMvc.perform(post("/api/v1/receipts/FAX").contentType(MediaType.APPLICATION_JSON).content(deliveredBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_CHANNEL"));

        mockMvc.perform(post("/api/v1/receipts/PUSH").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"providerMessageId\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.status").exists());

        mockMvc.perform(post("/api/v1/receipts/PUSH").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"providerMessageId\":\"\",\"status\":\"DELIVERED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.providerMessageId").exists());
    }

    private static final class InstantHolder {
        private final java.time.Instant now;

        private InstantHolder(java.time.Instant now) {
            this.now = now;
        }
    }
}
