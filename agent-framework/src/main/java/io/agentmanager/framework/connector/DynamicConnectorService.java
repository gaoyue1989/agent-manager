package io.agentmanager.framework.connector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.mcp.ChatRequestHeaders;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentscope.harness.agent.HarnessAgent;

@Service
public class DynamicConnectorService {

    private static final Logger log = LoggerFactory.getLogger(DynamicConnectorService.class);

    private final boolean enabled;
    private final ConnectorCatalogClient catalogClient;
    private final McpToolRegistrar mcpToolRegistrar;

    @Autowired
    public DynamicConnectorService(
            @Value("${buddy.connector.enabled:${BUDDY_CONNECTOR_REGISTRY_ENABLED:false}}") boolean enabled,
            @Value("${buddy.connector.chat-internal-url:${BUDDY_CHAT_INTERNAL_URL:}}") String chatInternalUrl,
            @Value("${buddy.connector.internal-token:${BUDDY_INTERNAL_TOKEN:}}") String internalToken,
            @Value("${buddy.connector.request-timeout-ms:${BUDDY_CONNECTOR_FETCH_TIMEOUT_MS:5000}}") long timeoutMs,
            @Value("${buddy.connector.cache-ttl-seconds:${BUDDY_CONNECTOR_CACHE_TTL_SECONDS:300}}") long cacheTtlSeconds,
            McpToolRegistrar mcpToolRegistrar) {
        this(enabled, new ConnectorCatalogClient(
            enabled,
            chatInternalUrl,
            internalToken,
            Duration.ofMillis(Math.max(1, timeoutMs)),
            Duration.ofSeconds(Math.max(0, cacheTtlSeconds))), mcpToolRegistrar);
    }

    public DynamicConnectorService(boolean enabled, ConnectorCatalogClient catalogClient,
                                   McpToolRegistrar mcpToolRegistrar) {
        this.enabled = enabled;
        this.catalogClient = catalogClient;
        this.mcpToolRegistrar = mcpToolRegistrar;
    }

    public boolean enabled() {
        return enabled;
    }

    public List<ConnectorSpec> validate(List<ConnectorSpec> raw) {
        return ConnectorSpecs.validate(raw);
    }

    public List<ConnectorMaterial> resolve(List<ConnectorSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return List.of();
        }
        if (!enabled) {
            throw new ConnectorException("connector_registry_disabled", "连接器注册中心未启用");
        }
        var materials = new ArrayList<ConnectorMaterial>(specs.size());
        for (var spec : specs) {
            materials.add(catalogClient.fetch(spec));
        }
        return List.copyOf(materials);
    }

    public void ensureRegistered(HarnessAgent agent, List<ConnectorMaterial> materials) {
        if (materials == null || materials.isEmpty()) {
            return;
        }
        if (agent == null || agent.getToolkit() == null) {
            throw new ConnectorException("connector_unavailable", "连接器初始化失败: 运行时尚未就绪");
        }
        var toolkit = agent.getToolkit();
        for (var material : materials) {
            try {
                mcpToolRegistrar.registerDynamicConnector(
                    toolkit, material.definition(), material.credentials());
            } catch (ConnectorException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("[connector] register failed: {}@{} reason={}",
                    material.definition().connectorKey(),
                    material.definition().version(),
                    e.getClass().getSimpleName());
                throw new ConnectorException("connector_unavailable", "连接器初始化失败", e);
            }
        }
    }

    public Set<String> forwardHeaderNames(List<ConnectorMaterial> materials) {
        var names = new LinkedHashSet<String>();
        if (materials == null) {
            return names;
        }
        for (var material : materials) {
            for (var server : material.definition().servers()) {
                var rule = server.userHeaders();
                if (rule == null) {
                    continue;
                }
                collectForwardNames(rule.headers(), names);
                collectForwardNames(rule.arguments(), names);
            }
        }
        return names;
    }

    private static void collectForwardNames(Map<String, String> mappings, Set<String> names) {
        for (var metaKey : mappings.values()) {
            if (metaKey != null && metaKey.startsWith(ChatRequestHeaders.META_KEY_PREFIX)) {
                names.add(metaKey.substring(ChatRequestHeaders.META_KEY_PREFIX.length()));
            }
        }
    }
}
