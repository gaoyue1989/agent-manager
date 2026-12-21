package io.agentmanager.framework.service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.connector.ConnectorDefinition;
import io.agentmanager.framework.connector.ConnectorMcpServerSpec;
import io.agentmanager.framework.mcp.DirectReturnMcpTool;
import io.agentmanager.framework.mcp.UserHeaderRule;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class DynamicConnectorRegistrationTest {

    @TempDir
    Path tempDir;

    private McpToolRegistrar registrar() {
        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            tempDir.toString(),
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain,text/markdown,text/csv,application/pdf", 5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults());
        return new McpToolRegistrar(props);
    }

    private static McpClientWrapper fakeWrapper(String name, List<McpSchema.Tool> tools) {
        return new McpClientWrapper(name) {
            @Override
            public Mono<Void> initialize() {
                return Mono.empty();
            }

            @Override
            public Mono<List<McpSchema.Tool>> listTools() {
                return Mono.just(tools);
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
                return Mono.error(new UnsupportedOperationException());
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments,
                                                           Map<String, Object> meta) {
                return Mono.error(new UnsupportedOperationException());
            }

            @Override
            public void close() {
            }
        };
    }

    private static McpSchema.Tool tool(String name) {
        return new McpSchema.Tool(name, "", "desc-" + name, null, null, null, null);
    }

    private static ConnectorDefinition definition(String key, String version, ConnectorMcpServerSpec server) {
        String slug = version.replace('.', '-');
        return new ConnectorDefinition(key, version, "sha-" + key + "-" + version, List.of(server));
    }

    @Test
    void registrationUsesStableNamespaceFiltersAndPermissions() throws Exception {
        var registrar = registrar();
        var toolkit = mock(Toolkit.class);
        var server = new ConnectorMcpServerSpec("jira", "streamableHttp", "https://mcp.example.test/jira",
            Map.of(), null, false, Map.of("create_issue", "ask", "delete_issue", "deny"),
            Set.of("search", "create_issue", "delete_issue"), Set.of(), Set.of("search"), UserHeaderRule.EMPTY);
        var def = definition("jira", "1.2.0", server);
        var fake = fakeWrapper("jira#0", List.of(tool("search"), tool("create_issue"), tool("delete_issue"), tool("hidden")));

        registrar.registerDynamicConnector(toolkit, def, Map.of(), s -> fake);

        assertEquals(List.of("mcp__jira__v1-2-0__search", "mcp__jira__v1-2-0__create_issue",
                "mcp__jira__v1-2-0__delete_issue"),
            captorNames(toolkit, 3));
        var toolInfos = registrar.getToolsByServer("jira__v1-2-0");
        assertEquals(3, toolInfos.size());
        assertTrue(toolInfos.stream().anyMatch(info -> info.displayName().equals("mcp__jira__v1-2-0__search")
            && info.directReturn()));
        assertTrue(registrar.isDynamicTool("mcp__jira__v1-2-0__search"));
        assertFalse(registrar.isDynamicTool("mcp__other__search"));
        verify(toolkit, never()).removeTool(any());

        var captured = captorTools(toolkit, 3);
        var search = captured.stream().filter(t -> t.getName().equals("mcp__jira__v1-2-0__search")).findFirst().orElseThrow();
        assertInstanceOf(DirectReturnMcpTool.class, search);
        assertEquals(PermissionBehavior.ALLOW,
            ((ToolBase) search).checkPermissions(Map.of(), null).block().getBehavior());

        var create = captured.stream().filter(t -> t.getName().equals("mcp__jira__v1-2-0__create_issue")).findFirst().orElseThrow();
        assertEquals(PermissionBehavior.ASK,
            ((ToolBase) create).checkPermissions(Map.of(), null).block().getBehavior());

        var delete = captured.stream().filter(t -> t.getName().equals("mcp__jira__v1-2-0__delete_issue")).findFirst().orElseThrow();
        assertEquals(PermissionBehavior.DENY,
            ((ToolBase) delete).checkPermissions(Map.of(), null).block().getBehavior());
    }

    @Test
    void differentConnectorsAndVersionsDoNotCollideAndRepeatIsIdempotent() throws Exception {
        var registrar = registrar();
        var toolkit = mock(Toolkit.class);
        var server = new ConnectorMcpServerSpec("svc", "sse", "https://mcp.example.test", Map.of(), null,
            true, Map.of(), null, Set.of(), Set.of(), UserHeaderRule.EMPTY);
        var jira = definition("jira", "1.2.0", server);
        var jira101 = definition("jira", "1.0.1", server);
        var github = definition("github", "1.2.0", server);
        var fake = fakeWrapper("svc", List.of(tool("search")));

        registrar.registerDynamicConnector(toolkit, jira, Map.of(), s -> fake);
        registrar.registerDynamicConnector(toolkit, github, Map.of(), s -> fake);
        registrar.registerDynamicConnector(toolkit, jira101, Map.of(), s -> fake);
        registrar.registerDynamicConnector(toolkit, jira, Map.of(), s -> fake);

        assertEquals(List.of("mcp__jira__v1-2-0__search", "mcp__github__v1-2-0__search",
                "mcp__jira__v1-0-1__search"), captorNames(toolkit, 3));
        verify(toolkit, times(3)).registerTool(any(AgentTool.class));
        assertEquals(3, registrar.getDynamicTools().size());
        assertEquals(PermissionBehavior.ALLOW,
            ((ToolBase) captorTools(toolkit, 3).get(0)).checkPermissions(Map.of(), null).block().getBehavior());
        assertTrue(((ToolBase) captorTools(toolkit, 3).get(0)).isReadOnly());
    }

    private static List<String> captorNames(Toolkit toolkit, int times) {
        return captorTools(toolkit, times).stream().map(AgentTool::getName).toList();
    }

    private static List<AgentTool> captorTools(Toolkit toolkit, int times) {
        var captor = org.mockito.ArgumentCaptor.forClass(AgentTool.class);
        verify(toolkit, times(times)).registerTool(captor.capture());
        return new ArrayList<>(captor.getAllValues());
    }
}
