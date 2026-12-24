package io.agentmanager.framework.connector;

import java.util.Map;
import java.util.Set;

import io.agentmanager.framework.mcp.UserHeaderRule;

public record ConnectorMcpServerSpec(
    String key,
    String transport,
    String url,
    Map<String, String> headers,
    AuthSpec auth,
    boolean readOnly,
    Map<String, String> toolPermissions,
    Set<String> enabledTools,
    Set<String> disabledTools,
    Set<String> directReturn,
    UserHeaderRule userHeaders
) {

    public record AuthSpec(String type, String credentialKey, String headerName, String prefix) {
    }
}
