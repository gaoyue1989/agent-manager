package io.agentmanager.framework.connector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectorSpecsTest {

    @Test
    void validateShouldNormalizeAndDeriveNamespace() {
        var specs = ConnectorSpecs.validate(List.of(
            new ConnectorSpec(" jira ", " 1.2.0 "),
            new ConnectorSpec("github", "2.0.1")));
        assertEquals(List.of(new ConnectorSpec("jira", "1.2.0"), new ConnectorSpec("github", "2.0.1")), specs);
        assertEquals("jira__v1-2-0", specs.get(0).serverName());
        assertEquals("mcp__jira__v1-2-0__", specs.get(0).toolPrefix());
        assertNull(ConnectorSpecs.validate(null));
    }

    @Test
    void validateShouldRejectInvalidEntries() {
        assertThrows(ConnectorException.class, () -> ConnectorSpecs.validate(List.of(new ConnectorSpec("Jira", "1.0.0"))));
        assertThrows(ConnectorException.class, () -> ConnectorSpecs.validate(List.of(new ConnectorSpec("jira", "1.0"))));
        assertThrows(ConnectorException.class, () -> ConnectorSpecs.validate(List.of(new ConnectorSpec("jira", "1.0.0"), new ConnectorSpec("jira", "1.0.0"))));
        assertThrows(ConnectorException.class, () -> ConnectorSpecs.validate(List.of(new ConnectorSpec("", "1.0.0"))));
        var tooMany = new ArrayList<ConnectorSpec>();
        for (int i = 0; i <= ConnectorSpecs.MAX_CONNECTORS; i++) {
            tooMany.add(new ConnectorSpec("c" + i, "1.0.0"));
        }
        assertThrows(ConnectorException.class, () -> ConnectorSpecs.validate(tooMany));
    }

    @Test
    void fromRawShouldParseMapListAndRejectBadTypes() {
        var specs = ConnectorSpecs.fromRaw(List.of(Map.of("connectorKey", "jira", "version", "1.2.0")));
        assertEquals(List.of(new ConnectorSpec("jira", "1.2.0")), specs);
        assertNull(ConnectorSpecs.fromRaw(null));
        var ex = assertThrows(ConnectorException.class, () -> ConnectorSpecs.fromRaw(Map.of("connectorKey", "jira")));
        assertTrue(ex.getMessage().startsWith("invalid_connectors:"));
        assertThrows(ConnectorException.class, () -> ConnectorSpecs.fromRaw(List.of(Map.of("connectorKey", 123, "version", "1.0.0"))));
    }

    @Test
    void fromMetadataShouldParseRoundTripAndJsonString() {
        var specs = List.of(new ConnectorSpec("jira", "1.2.0"));
        assertEquals(specs, ConnectorSpecs.fromMetadata("""
            [{"connectorKey":"jira","version":"1.2.0"}]
            """));
        assertEquals(specs, ConnectorSpecs.fromMetadata(List.of(Map.of("connectorKey", "jira", "version", "1.2.0"))));
    }
}
