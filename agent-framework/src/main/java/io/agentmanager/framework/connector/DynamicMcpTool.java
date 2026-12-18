package io.agentmanager.framework.connector;

import java.util.Map;

import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpTool;
import reactor.core.publisher.Mono;

public final class DynamicMcpTool extends McpTool {

    private final String behavior;

    public DynamicMcpTool(
            String name,
            String remoteName,
            String description,
            Map<String, Object> parameters,
            Map<String, Object> outputSchema,
            McpClientWrapper clientWrapper,
            String serverName,
            boolean readOnly,
            String behavior) {
        super(name, remoteName, description, parameters, outputSchema, clientWrapper, null, serverName, readOnly);
        this.behavior = behavior == null ? "allow" : behavior;
    }

    @Override
    public Mono<PermissionDecision> checkPermissions(Map<String, Object> toolInput,
                                                     PermissionContextState context) {
        return Mono.just(switch (behavior) {
            case "deny" -> PermissionDecision.deny("Connector tool '" + getName() + "' is denied by connector permissions");
            case "ask" -> PermissionDecision.ask("Connector tool '" + getName() + "' requires confirmation");
            default -> PermissionDecision.allow("Connector tool '" + getName() + "' is allowed by connector permissions");
        });
    }
}
