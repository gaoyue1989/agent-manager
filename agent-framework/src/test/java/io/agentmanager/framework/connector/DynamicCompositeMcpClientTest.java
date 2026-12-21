package io.agentmanager.framework.connector;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.mcp.UserHeaderRule;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamicCompositeMcpClientTest {

    private static McpClientWrapper wrapper(String name, List<McpSchema.Tool> tools, AtomicReference<String> calledTool) {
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
                return callTool(toolName, arguments, null);
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments,
                                                           Map<String, Object> meta) {
                calledTool.set(toolName);
                return Mono.just(new McpSchema.CallToolResult(List.of(), false));
            }

            @Override
            public void close() {
            }
        };
    }

    private static ConnectorMcpServerSpec spec(String key) {
        return new ConnectorMcpServerSpec(key, "streamableHttp", "https://example.test", Map.of(), null,
            false, Map.of(), null, java.util.Set.of(), java.util.Set.of(), UserHeaderRule.EMPTY);
    }

    private static McpSchema.Tool tool(String name) {
        return new McpSchema.Tool(name, "", "desc", null, null, null, null);
    }

    @Test
    void routesRemoteToolNameToOwningServer() {
        var called = new AtomicReference<String>();
        var composite = new DynamicCompositeMcpClient("conn__v1-0-0", List.of(
            DynamicCompositeMcpClient.delegate(spec("a"), wrapper("a", List.of(tool("search")), called)),
            DynamicCompositeMcpClient.delegate(spec("b"), wrapper("b", List.of(tool("create")), called))));
        var result = composite.callTool("create", Map.of()).block();
        assertEquals("create", called.get());
        assertTrue(result != null);
        assertEquals(2, composite.listTools().block().size());
    }

    @Test
    void duplicateToolNamesAcrossServersAreRejected() {
        var composite = new DynamicCompositeMcpClient("conn__v1-0-0", List.of(
            DynamicCompositeMcpClient.delegate(spec("a"), wrapper("a", List.of(tool("search")), new AtomicReference<>())),
            DynamicCompositeMcpClient.delegate(spec("b"), wrapper("b", List.of(tool("search")), new AtomicReference<>()))));
        var ex = assertThrows(ConnectorException.class, composite::listServerTools);
        assertEquals("connector_rejected", ex.code());
    }
}
