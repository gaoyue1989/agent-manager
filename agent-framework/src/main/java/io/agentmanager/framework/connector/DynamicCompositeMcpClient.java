package io.agentmanager.framework.connector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;

public final class DynamicCompositeMcpClient extends McpClientWrapper {

    private static final Duration IO_TIMEOUT = Duration.ofSeconds(15);

    private final List<ServerDelegate> delegates;
    private final Map<String, McpClientWrapper> toolRoutes = new ConcurrentHashMap<>();
    private volatile boolean initialized;
    private volatile List<ServerTools> serverTools;

    public record ServerDelegate(ConnectorMcpServerSpec spec, McpClientWrapper wrapper) {
    }

    public record ServerTools(ConnectorMcpServerSpec spec, List<McpSchema.Tool> tools) {
    }

    public DynamicCompositeMcpClient(String name, List<ServerDelegate> delegates) {
        super(name);
        this.delegates = List.copyOf(delegates);
    }

    public static ServerDelegate delegate(ConnectorMcpServerSpec spec, McpClientWrapper wrapper) {
        return new ServerDelegate(spec, wrapper);
    }

    public synchronized void ensureInitialized() {
        if (initialized) {
            return;
        }
        for (var delegate : delegates) {
            try {
                delegate.wrapper().initialize().block(IO_TIMEOUT);
            } catch (RuntimeException e) {
                throw new ConnectorException("connector_unavailable", "连接器初始化失败",
                    e);
            }
        }
        initialized = true;
    }

    public List<ServerTools> listServerTools() {
        var cached = serverTools;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (serverTools != null) {
                return serverTools;
            }
            ensureInitialized();
            var seen = new LinkedHashMap<String, McpClientWrapper>();
            var result = new ArrayList<ServerTools>(delegates.size());
            for (var delegate : delegates) {
                List<McpSchema.Tool> tools;
                try {
                    tools = delegate.wrapper().listTools().block(IO_TIMEOUT);
                } catch (RuntimeException e) {
                    throw new ConnectorException("connector_unavailable", "连接器工具列表读取失败", e);
                }
                if (tools == null) {
                    tools = List.of();
                }
                for (var tool : tools) {
                    if (seen.putIfAbsent(tool.name(), delegate.wrapper()) != null) {
                        throw new ConnectorException("connector_rejected",
                            "连接器解析失败: 工具名冲突 " + tool.name());
                    }
                    toolRoutes.put(tool.name(), delegate.wrapper());
                }
                result.add(new ServerTools(delegate.spec(), List.copyOf(tools)));
            }
            serverTools = List.copyOf(result);
            return serverTools;
        }
    }

    @Override
    public Mono<Void> initialize() {
        return Mono.fromRunnable(this::ensureInitialized);
    }

    @Override
    public Mono<List<McpSchema.Tool>> listTools() {
        return Mono.fromSupplier(() -> {
            var all = new ArrayList<McpSchema.Tool>();
            for (var server : listServerTools()) {
                all.addAll(server.tools());
            }
            return all;
        });
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
        return callTool(toolName, arguments, null);
    }

    @Override
    public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments,
                                                   Map<String, Object> meta) {
        return Mono.defer(() -> {
            listServerTools();
            var wrapper = toolRoutes.get(toolName);
            if (wrapper == null) {
                return Mono.error(new IllegalArgumentException("Unknown MCP tool: " + toolName));
            }
            return wrapper.callTool(toolName, arguments, meta);
        });
    }

    @Override
    public void close() {
        for (var delegate : delegates) {
            try {
                delegate.wrapper().close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
