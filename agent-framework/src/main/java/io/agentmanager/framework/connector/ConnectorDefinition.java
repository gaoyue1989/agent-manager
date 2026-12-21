package io.agentmanager.framework.connector;

import java.util.List;

public record ConnectorDefinition(
    String connectorKey,
    String version,
    String checksum,
    List<ConnectorMcpServerSpec> servers
) {

    public String versionSlug() {
        var parts = version.split("\\.");
        return parts[0] + "-" + parts[1] + "-" + parts[2];
    }

    public String serverName() {
        return connectorKey + "__v" + versionSlug();
    }
}
