package io.agentmanager.framework.connector;

public record ConnectorSpec(String connectorKey, String version) {

    public String versionSlug() {
        var parts = version.split("\\.");
        return parts[0] + "-" + parts[1] + "-" + parts[2];
    }

    public String serverName() {
        return connectorKey + "__v" + versionSlug();
    }

    public String toolPrefix() {
        return "mcp__" + serverName() + "__";
    }
}
