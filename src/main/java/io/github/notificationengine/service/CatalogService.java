package io.github.notificationengine.service;

import io.github.notificationengine.api.ApiException;
import io.github.notificationengine.domain.FallbackPolicy;
import io.github.notificationengine.domain.NotificationTemplate;
import io.github.notificationengine.repository.PolicyRepository;
import io.github.notificationengine.repository.TemplateRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CatalogService {

    private final PolicyRepository policyRepository;
    private final TemplateRepository templateRepository;

    public CatalogService(PolicyRepository policyRepository, TemplateRepository templateRepository) {
        this.policyRepository = policyRepository;
        this.templateRepository = templateRepository;
    }

    @Transactional(readOnly = true)
    public List<FallbackPolicy> listPolicies() {
        return policyRepository.findAll();
    }

    @Transactional(readOnly = true)
    public FallbackPolicy getPolicy(String policyKey) {
        return policyRepository.findByKey(policyKey)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "POLICY_NOT_FOUND",
                        "Fallback policy not found: " + policyKey));
    }

    @Transactional(readOnly = true)
    public List<NotificationTemplate> listTemplates() {
        return templateRepository.findAll();
    }

    @Transactional(readOnly = true)
    public NotificationTemplate getTemplate(String templateKey) {
        return templateRepository.findByKey(templateKey)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TEMPLATE_NOT_FOUND",
                        "Template not found: " + templateKey));
    }
}
