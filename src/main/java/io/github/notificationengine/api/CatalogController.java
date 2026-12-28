package io.github.notificationengine.api;

import io.github.notificationengine.channel.ChannelGateway;
import io.github.notificationengine.channel.ProviderCircuitBreaker;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.FallbackPolicy;
import io.github.notificationengine.domain.NotificationTemplate;
import io.github.notificationengine.service.CatalogService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class CatalogController {

    private final CatalogService catalogService;
    private final ChannelGateway channelGateway;

    public CatalogController(CatalogService catalogService, ChannelGateway channelGateway) {
        this.catalogService = catalogService;
        this.channelGateway = channelGateway;
    }

    @GetMapping("/policies")
    public List<FallbackPolicy> policies() {
        return catalogService.listPolicies();
    }

    @GetMapping("/policies/{policyKey}")
    public FallbackPolicy policy(@PathVariable String policyKey) {
        return catalogService.getPolicy(policyKey);
    }

    @GetMapping("/templates")
    public List<NotificationTemplate> templates() {
        return catalogService.listTemplates();
    }

    @GetMapping("/templates/{templateKey}")
    public NotificationTemplate template(@PathVariable String templateKey) {
        return catalogService.getTemplate(templateKey);
    }

    @GetMapping("/providers")
    public Map<Channel, ProviderCircuitBreaker.State> providers() {
        return channelGateway.circuitStates();
    }
}
