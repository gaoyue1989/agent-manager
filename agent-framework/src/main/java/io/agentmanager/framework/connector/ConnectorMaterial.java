package io.agentmanager.framework.connector;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ConnectorMaterial {

    private final ConnectorDefinition definition;
    private final Map<String, String> credentials;

    public ConnectorMaterial(ConnectorDefinition definition, Map<String, String> credentials) {
        this.definition = definition;
        this.credentials = credentials == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(credentials));
    }

    public ConnectorDefinition definition() {
        return definition;
    }

    public Map<String, String> credentials() {
        return credentials;
    }

    @Override
    public String toString() {
        return "ConnectorMaterial{definition=" + definition + ", credentials=[REDACTED]}";
    }
}
