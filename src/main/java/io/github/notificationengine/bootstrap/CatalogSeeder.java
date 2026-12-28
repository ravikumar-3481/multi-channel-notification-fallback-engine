package io.github.notificationengine.bootstrap;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.FallbackPolicy;
import io.github.notificationengine.domain.NotificationTemplate;
import io.github.notificationengine.domain.PlanStep;
import io.github.notificationengine.domain.Priority;
import io.github.notificationengine.domain.TemplateVariant;
import io.github.notificationengine.repository.PolicyRepository;
import io.github.notificationengine.repository.TemplateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Seeds starter fallback policies and notification templates. Existing catalog rows are never
 * overwritten, so operator-managed catalog changes survive restarts.
 */
@Component
@Order(10)
public class CatalogSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CatalogSeeder.class);

    private final PolicyRepository policyRepository;
    private final TemplateRepository templateRepository;
    private final Clock clock;

    public CatalogSeeder(PolicyRepository policyRepository, TemplateRepository templateRepository, Clock clock) {
        this.policyRepository = policyRepository;
        this.templateRepository = templateRepository;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        Instant now = clock.instant();
        seedPolicies(now);
        seedTemplates(now);
    }

    private void seedPolicies(Instant now) {
        List<FallbackPolicy> policies = List.of(
                new FallbackPolicy("TRANSACTIONAL", 1, "Transactional",
                        "Push first, then SMS, then email. Balanced for time-sensitive but non-critical updates.",
                        List.of(
                                new PlanStep(Channel.PUSH, 1, 5, 2.0, 15),
                                new PlanStep(Channel.SMS, 2, 5, 2.0, 30),
                                new PlanStep(Channel.EMAIL, 3, 10, 2.0, 120)
                        ), now, now),
                new FallbackPolicy("CRITICAL_SECURITY", 1, "Critical security",
                        "SMS first for OTPs and security alerts. Bypasses recipient quiet hours.",
                        List.of(
                                new PlanStep(Channel.SMS, 2, 3, 2.0, 20),
                                new PlanStep(Channel.PUSH, 1, 3, 2.0, 15),
                                new PlanStep(Channel.EMAIL, 2, 10, 2.0, 120)
                        ), now, now),
                new FallbackPolicy("ENGAGEMENT", 1, "Engagement",
                        "Low-priority email-first plan with a push fallback. Never sends SMS.",
                        List.of(
                                new PlanStep(Channel.EMAIL, 2, 30, 2.0, 300),
                                new PlanStep(Channel.PUSH, 1, 30, 2.0, 60)
                        ), now, now)
        );
        for (FallbackPolicy policy : policies) {
            if (!policyRepository.existsByKey(policy.policyKey())) {
                policyRepository.insert(policy);
                log.info("Seeded fallback policy {} v{}", policy.policyKey(), policy.version());
            }
        }
    }

    private void seedTemplates(Instant now) {
        Map<Channel, TemplateVariant> otpVariants = variants(
                new TemplateVariant(null,
                        "{{purpose}} code",
                        "Your verification code is {{code}}. It expires in 5 minutes."),
                new TemplateVariant(null,
                        null,
                        "{{code}} is your {{purpose}} verification code. It expires in 5 minutes. Never share it."),
                new TemplateVariant("Your {{purpose}} verification code",
                        null,
                        "Hi {{name}},\n\nYour {{purpose}} verification code is {{code}}. It expires in 5 minutes.\n\nIf you did not request this code, you can ignore this email.")
        );
        Map<Channel, TemplateVariant> paymentVariants = variants(
                new TemplateVariant(null,
                        "Payment failed",
                        "Hi {{name}}, we couldn't charge {{amount}} for invoice {{invoiceId}}. Please update your payment method."),
                new TemplateVariant(null,
                        null,
                        "Hi {{name}}, payment of {{amount}} for invoice {{invoiceId}} failed. Please update your payment method."),
                new TemplateVariant("Payment failed for invoice {{invoiceId}}",
                        null,
                        "Hi {{name}},\n\nWe could not charge {{amount}} for invoice {{invoiceId}}. Please update your payment method to avoid service interruption.")
        );
        Map<Channel, TemplateVariant> shippedVariants = variants(
                new TemplateVariant(null,
                        "Order {{orderId}} shipped",
                        "Hi {{name}}, your order is on its way. Tap to track it."),
                new TemplateVariant(null,
                        null,
                        "Hi {{name}}, your order {{orderId}} has shipped. Track it here: {{trackingUrl}}"),
                new TemplateVariant("Your order {{orderId}} has shipped",
                        null,
                        "Hi {{name}},\n\nGood news - your order {{orderId}} is on its way.\n\nTrack your package: {{trackingUrl}}")
        );
        Map<Channel, TemplateVariant> digestVariants = new EnumMap<>(Channel.class);
        digestVariants.put(Channel.PUSH, new TemplateVariant(null, "Your weekly digest",
                "Hi {{name}}, {{highlights}}"));
        digestVariants.put(Channel.EMAIL, new TemplateVariant("{{name}}, here's your weekly digest", null,
                "Hi {{name}},\n\n{{highlights}}\n\nUnsubscribe: {{unsubscribeUrl}}"));

        List<NotificationTemplate> templates = List.of(
                new NotificationTemplate("otp-code", "One-time passcode",
                        "Critical verification code. Expires after 5 minutes.", "CRITICAL_SECURITY",
                        Priority.CRITICAL, 300, otpVariants, now, now),
                new NotificationTemplate("payment-failed", "Payment failed",
                        "A customer payment failed and needs attention.", "TRANSACTIONAL",
                        Priority.HIGH, 86400, paymentVariants, now, now),
                new NotificationTemplate("order-shipped", "Order shipped",
                        "Shipping confirmation with tracking link.", "TRANSACTIONAL",
                        Priority.NORMAL, 604800, shippedVariants, now, now),
                new NotificationTemplate("weekly-digest", "Weekly digest",
                        "Low-priority engagement email with push fallback.", "ENGAGEMENT",
                        Priority.LOW, 604800, digestVariants, now, now)
        );
        for (NotificationTemplate template : templates) {
            if (!templateRepository.existsByKey(template.templateKey())) {
                templateRepository.insert(template);
                log.info("Seeded notification template {}", template.templateKey());
            }
        }
    }

    private static Map<Channel, TemplateVariant> variants(TemplateVariant push, TemplateVariant sms, TemplateVariant email) {
        Map<Channel, TemplateVariant> variants = new EnumMap<>(Channel.class);
        variants.put(Channel.PUSH, push);
        variants.put(Channel.SMS, sms);
        variants.put(Channel.EMAIL, email);
        return variants;
    }
}
