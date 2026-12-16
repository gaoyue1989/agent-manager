package io.agentmanager.framework.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import reactor.core.publisher.Mono;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.model.OafConfig;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpToolRegistrarTest {

    @TempDir
    Path tempDir;

    private McpToolRegistrar registrar;

    @BeforeEach
    void setUp() {
        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            tempDir.toString(),
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain,text/markdown,text/csv,application/pdf", 5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
        registrar = new McpToolRegistrar(props);
    }

    private OafConfig.McpServerConfig mcp(String server, String configDir) {
        return new OafConfig.McpServerConfig("vendor", server, "1.0.0", configDir, true);
    }

    /** 构造仅含指定 MCP server 的 OAF 配置（registerAll 容错测试用） */
    private OafConfig oafWithServer(String server) {
        return new OafConfig(
            "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
            "Test agent", "@acme", "MIT",
            List.of(), "helper",
            List.of(), List.of(mcp(server, server)), List.of(), List.of(), List.of(),
            null,
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            null,
            Map.of()
        );
    }

    private void writeConfigYaml(String server, String content) throws Exception {
        var dir = tempDir.resolve(server);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.yaml"), content);
    }

    /** 真实 OAF 包布局：configDir=mcp-configs/{server}（backend agentgen.go 同款） */
    private void writePackageConfigYaml(String server, String content) throws Exception {
        var dir = tempDir.resolve("mcp-configs").resolve(server);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.yaml"), content);
    }

    @Test
    void shouldBuildSseClient() throws Exception {
        writeConfigYaml("weather", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        var wrapper = registrar.buildClient(mcp("weather", "weather"));
        assertNotNull(wrapper);
        assertEquals("weather", wrapper.getName());
        assertFalse(wrapper.isInitialized()); // 构建不连接
    }

    @Test
    void shouldBuildStdioClient() throws Exception {
        writeConfigYaml("local-py", """
            connection:
              type: stdio
              command: python
              args: ["mcp_server.py"]
            """);

        var wrapper = registrar.buildClient(mcp("local-py", "local-py"));
        assertNotNull(wrapper);
        assertEquals("local-py", wrapper.getName());
    }

    @Test
    void shouldBuildStreamableHttpClient() throws Exception {
        writeConfigYaml("http-api", """
            connection:
              type: streamableHttp
              url: https://api.example.com/mcp
            """);

        var wrapper = registrar.buildClient(mcp("http-api", "http-api"));
        assertNotNull(wrapper);
        assertEquals("http-api", wrapper.getName());
    }

    @Test
    void shouldBuildClientWithAuthEnvToken() throws Exception {
        writeConfigYaml("auth-mcp", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            auth:
              type: bearer
              token: ${TEST_MCP_TOKEN}
            """);

        // 环境变量未设置时替换为空字符串，构建不抛异常
        var wrapper = registrar.buildClient(mcp("auth-mcp", "auth-mcp"));
        assertNotNull(wrapper);
    }

    @Test
    void shouldBuildClientWithPlainToken() throws Exception {
        writeConfigYaml("auth-plain", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            auth:
              type: bearer
              token: static-token-123
            """);

        var wrapper = registrar.buildClient(mcp("auth-plain", "auth-plain"));
        assertNotNull(wrapper);
    }

    @Test
    void shouldReturnNullWhenConfigYamlMissing() {
        var wrapper = registrar.buildClient(mcp("missing", "missing"));
        assertNull(wrapper);
    }

    // ===== MCP Apps: McpResourceProxy 独立同步 client 构建 =====

    @Test
    void shouldBuildSyncClientForStreamableHttp() throws Exception {
        writeConfigYaml("sync-http", """
            connection:
              type: streamableHttp
              url: http://localhost:8811/mcp
            """);

        var client = registrar.buildSyncClient(mcp("sync-http", "sync-http"));
        assertNotNull(client);
        assertFalse(client.isInitialized()); // 构建不连接（懒连接由代理控制）
    }

    @Test
    void shouldBuildSyncClientForSse() throws Exception {
        writeConfigYaml("sync-sse", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        var client = registrar.buildSyncClient(mcp("sync-sse", "sync-sse"));
        assertNotNull(client);
        assertFalse(client.isInitialized());
    }

    @Test
    void shouldBuildSyncClientForStdio() throws Exception {
        writeConfigYaml("sync-stdio", """
            connection:
              type: stdio
              command: python
              args: ["mcp_server.py"]
            """);

        var client = registrar.buildSyncClient(mcp("sync-stdio", "sync-stdio"));
        assertNotNull(client);
    }

    @Test
    void shouldBuildSyncClientWithAuthToken() throws Exception {
        writeConfigYaml("sync-auth", """
            connection:
              type: streamableHttp
              url: http://localhost:8811/mcp
            auth:
              type: bearer
              token: ${TEST_MCP_TOKEN}
            """);

        var client = registrar.buildSyncClient(mcp("sync-auth", "sync-auth"));
        assertNotNull(client);
    }

    @Test
    void shouldReturnNullSyncClientWhenConfigMissing() {
        assertNull(registrar.buildSyncClient(mcp("sync-missing", "sync-missing")));
    }

    @Test
    void shouldReturnNullWhenConnectionSectionMissing() throws Exception {
        writeConfigYaml("no-conn", """
            vendor: block
            server: no-conn
            """);

        assertNull(registrar.buildClient(mcp("no-conn", "no-conn")));
    }

    @Test
    void shouldFallbackToServerDirWhenConfigDirNotExists() throws Exception {
        writeConfigYaml("fallback-server", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        // configDir 指向不存在的目录，回退到 server 名目录
        var wrapper = registrar.buildClient(mcp("fallback-server", "nonexistent-dir"));
        assertNotNull(wrapper);
        assertEquals("fallback-server", wrapper.getName());
    }

    @Test
    void shouldDetectReadOnlyPermission() throws Exception {
        writeConfigYaml("ro-server", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            permissions:
              read_only: true
            """);

        assertTrue(registrar.isReadOnlyConfigured(mcp("ro-server", "ro-server")));
    }

    @Test
    void shouldNotReadOnlyWhenPermissionAbsent() throws Exception {
        writeConfigYaml("rw-server", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        assertFalse(registrar.isReadOnlyConfigured(mcp("rw-server", "rw-server")));
    }

    @Test
    void shouldNotReadOnlyWhenPermissionFalse() throws Exception {
        writeConfigYaml("explicit-rw", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            permissions:
              read_only: false
            """);

        assertFalse(registrar.isReadOnlyConfigured(mcp("explicit-rw", "explicit-rw")));
    }

    private void writeActiveMcp(String server, String content) throws Exception {
        var dir = tempDir.resolve(server);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ActiveMCP.json"), content);
    }

    @Test
    void shouldLoadActiveMcpConfigWithEnabledFlags() throws Exception {
        writeActiveMcp("finance", """
            {
              "selectedTools": [
                {"name": "get_user_info", "enabled": true},
                {"name": "query_db", "enabled": true},
                {"name": "transfer_money", "enabled": false}
              ]
            }
            """);

        var config = registrar.loadActiveMcpConfig(mcp("finance", "finance"));

        assertNotNull(config);
        assertEquals(3, config.size());
        assertTrue(config.get("get_user_info"));
        assertTrue(config.get("query_db"));
        assertFalse(config.get("transfer_money"));
    }

    @Test
    void shouldReturnNullWhenActiveMcpMissing() throws Exception {
        writeConfigYaml("plain", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        var config = registrar.loadActiveMcpConfig(mcp("plain", "plain"));
        assertNull(config);
    }

    @Test
    void shouldReturnNullWhenActiveMcpCorrupt() throws Exception {
        writeActiveMcp("corrupt", "{invalid json!!");

        var config = registrar.loadActiveMcpConfig(mcp("corrupt", "corrupt"));
        assertNull(config);
    }

    @Test
    void shouldDefaultEnabledTrueWhenFieldAbsent() throws Exception {
        writeActiveMcp("implicit-enabled", """
            {
              "selectedTools": [
                {"name": "get_weather"},
                {"name": "query_db", "enabled": false}
              ]
            }
            """);

        var config = registrar.loadActiveMcpConfig(mcp("implicit-enabled", "implicit-enabled"));

        assertNotNull(config);
        assertTrue(config.get("get_weather"));   // 无 enabled 字段默认 true
        assertFalse(config.get("query_db"));
    }

    @Test
    void shouldLoadToolPermissions() throws Exception {
        writeConfigYaml("perm-server", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            permissions:
              read_only: false
              tools:
                list_directory: allow
                write_file: ask
                delete_file: deny
            """);

        var perms = registrar.loadToolPermissions(mcp("perm-server", "perm-server"));

        assertEquals(3, perms.size());
        assertEquals("allow", perms.get("list_directory"));
        assertEquals("ask", perms.get("write_file"));
        assertEquals("deny", perms.get("delete_file"));
    }

    @Test
    void shouldReturnEmptyWhenPermissionsAbsent() throws Exception {
        writeConfigYaml("no-perm", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        assertTrue(registrar.loadToolPermissions(mcp("no-perm", "no-perm")).isEmpty());
    }

    @Test
    void shouldIgnoreUnknownBehavior() throws Exception {
        writeConfigYaml("bad-perm", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            permissions:
              tools:
                read_file: allow
                write_file: ban
            """);

        var perms = registrar.loadToolPermissions(mcp("bad-perm", "bad-perm"));

        assertEquals(1, perms.size());
        assertEquals("allow", perms.get("read_file"));
        assertFalse(perms.containsKey("write_file"));
    }

    @Test
    void shouldCollectPermissionRulesFromRegisteredTools() throws Exception {
        // weather: get_weather=ask, update_weather=allow, delete_weather=deny（delete 未注册 → 忽略）
        writeConfigYaml("weather", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            permissions:
              tools:
                get_weather: ask
                update_weather: allow
                delete_weather: deny
            """);
        writeConfigYaml("finance", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        seedRegisteredTools("weather", "get_weather", "update_weather");
        seedRegisteredTools("finance", "query_db");

        var oaf = mock(OafConfig.class);
        when(oaf.runtimeConfig())
            .thenReturn(new OafConfig.RuntimeConfig(0.7, 4096, false, "dont_ask"));
        when(oaf.mcpServers())
            .thenReturn(List.of(mcp("weather", "weather"), mcp("finance", "finance")));

        var result = registrar.collectPermissionRules(oaf);

        assertEquals(PermissionMode.DONT_ASK, result.mode());
        // delete_weather 未注册被忽略；finance 无声明不产生规则；规则键 = 注册名（mcp__ 前缀）
        assertEquals(Map.of("mcp__weather__get_weather", "ask", "mcp__weather__update_weather", "allow"),
            result.tools());
        assertEquals(Set.of("mcp__weather__get_weather", "mcp__weather__update_weather", "mcp__finance__query_db"),
            result.mcpNames());
    }

    @Test
    void shouldFallbackToDefaultModeWhenInvalid() throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.runtimeConfig())
            .thenReturn(new OafConfig.RuntimeConfig(0.7, 4096, false, "banana"));
        when(oaf.mcpServers()).thenReturn(List.of());

        assertEquals(PermissionMode.DEFAULT, registrar.collectPermissionRules(oaf).mode());
    }

    /**
     * 合成 server（issue #415）：包内 mcp-configs/openviking/config.yaml 仅 permissions.tools
     * （permissions-only，无 connection 节）时，collectPermissionRules 输出
     * mcp__openviking__{tool} 键规则——合成 server 权限唯一真相源，修复前注册点硬编码
     * 空 Map 致 ask/deny 规则被静默丢弃。
     */
    @Test
    void shouldCollectPermissionRulesFromSyntheticServerPermissionsOnlyConfig() throws Exception {
        writePackageConfigYaml("openviking", """
            permissions:
              tools:
                write: ask
                read: deny
            """);
        var synthetic = HarnessAgentFactory.syntheticOpenvikingServerConfig();
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(
            new McpSchema.Tool("write", "", "desc", null, null, null, null),
            new McpSchema.Tool("read", "", "desc", null, null, null, null))));
        assertEquals("openviking", registrar.registerSyntheticClient(new Toolkit(), synthetic, () -> wrapper));

        var oaf = mock(OafConfig.class);
        when(oaf.runtimeConfig())
            .thenReturn(new OafConfig.RuntimeConfig(0.7, 4096, false, "default"));
        // frontmatter 不声明 openviking（注入守卫保证两者互斥）：规则仍须来自合成 server 的包内声明
        when(oaf.mcpServers()).thenReturn(List.of());

        var result = registrar.collectPermissionRules(oaf);

        assertEquals(Map.of("mcp__openviking__write", "ask", "mcp__openviking__read", "deny"), result.tools());
        assertTrue(result.mcpNames().containsAll(Set.of("mcp__openviking__write", "mcp__openviking__read")));
    }

    /**
     * 同名声明后的规则归属（issue #415 评审 g1）：gen1 合成注入装载的权限缓存不得覆盖
     * gen2 declared 声明的规则——frontmatter 声明该名后，规则唯一来自 declared 链路对
     * config.yaml 的现读，合成注册表残留值被跳过。
     */
    @Test
    void syntheticRegistryEntriesShouldNotOverrideDeclaredSameNameRules() throws Exception {
        writePackageConfigYaml("openviking", """
            permissions:
              tools:
                write: ask
            """);
        var synthetic = HarnessAgentFactory.syntheticOpenvikingServerConfig();
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(
            new McpSchema.Tool("write", "", "desc", null, null, null, null))));
        assertEquals("openviking", registrar.registerSyntheticClient(new Toolkit(), synthetic, () -> wrapper));

        // gen2：同名声明 + 文件更新（write: deny）——declared 现读必须胜出合成残留缓存值
        writePackageConfigYaml("openviking", """
            permissions:
              tools:
                write: deny
            """);
        var oaf = mock(OafConfig.class);
        when(oaf.runtimeConfig())
            .thenReturn(new OafConfig.RuntimeConfig(0.7, 4096, false, "default"));
        when(oaf.mcpServers()).thenReturn(List.of(
            new OafConfig.McpServerConfig("openviking", "openviking", "1.0.0", "mcp-configs/openviking", false)));

        var result = registrar.collectPermissionRules(oaf);

        assertEquals(Map.of("mcp__openviking__write", "deny"), result.tools(),
            "同名声明后规则唯一来自 declared 现读，合成注册表残留不得覆盖");
    }

    /**
     * 合成 server 真实包布局（issue #479）：权限装载必须落包内
     * {@code mcp-configs/openviking/config.yaml}（文档规定位置）。修复前生产构造
     * configDir="" 使 resolveMcpDir 查 {包根}/openviking/config.yaml，文档位置声明
     * 被静默忽略（write/delete 按 bypass 放行）。
     */
    @Test
    void syntheticServerShouldLoadPermissionsFromRealPackageLayout() throws Exception {
        writePackageConfigYaml("openviking", """
            permissions:
              tools:
                write: ask
                delete: deny
            """);
        var synthetic = HarnessAgentFactory.syntheticOpenvikingServerConfig();
        assertEquals("mcp-configs/openviking", synthetic.configDir());
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(
            new McpSchema.Tool("write", "", "desc", null, null, null, null),
            new McpSchema.Tool("delete", "", "desc", null, null, null, null))));
        assertEquals("openviking", registrar.registerSyntheticClient(new Toolkit(), synthetic, () -> wrapper));

        var oaf = mock(OafConfig.class);
        when(oaf.runtimeConfig())
            .thenReturn(new OafConfig.RuntimeConfig(0.7, 4096, false, "default"));
        when(oaf.mcpServers()).thenReturn(List.of());

        var result = registrar.collectPermissionRules(oaf);

        assertEquals(Map.of("mcp__openviking__write", "ask", "mcp__openviking__delete", "deny"), result.tools());
    }

    /**
     * 缺省行为不变（issue #479）：包内无 mcp-configs/{server}/config.yaml 时合成 server
     * 权限为空 Map（不限制），不因目录回退分支产生意外装载。
     */
    @Test
    void syntheticServerWithoutPackageConfigShouldKeepEmptyPermissions() throws Exception {
        var synthetic = HarnessAgentFactory.syntheticOpenvikingServerConfig();
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(
            new McpSchema.Tool("write", "", "desc", null, null, null, null))));
        assertEquals("openviking", registrar.registerSyntheticClient(new Toolkit(), synthetic, () -> wrapper));

        var oaf = mock(OafConfig.class);
        when(oaf.runtimeConfig())
            .thenReturn(new OafConfig.RuntimeConfig(0.7, 4096, false, "default"));
        when(oaf.mcpServers()).thenReturn(List.of());

        var result = registrar.collectPermissionRules(oaf);

        assertTrue(result.tools().isEmpty());
    }

    // ===== MCP Apps: ui 静态声明解析 =====

    @Test
    void shouldLoadUiMappingWithToolsAppOnlyAndCsp() throws Exception {
        writeConfigYaml("weather", """
            connection:
              type: streamableHttp
              url: http://localhost:8811/mcp
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
                get_forecast: "ui://weather/forecast.html"
              app_only:
                refresh_dashboard: "ui://weather/mcp-app.html"
              csp:
                connect_domains: ["https://api.weather.com"]
                resource_domains: ["https://cdn.jsdelivr.net"]
            """);

        var mapping = registrar.loadUiMapping(mcp("weather", "weather"));

        assertEquals(2, mapping.tools().size());
        assertEquals("ui://weather/mcp-app.html", mapping.tools().get("get_weather"));
        assertEquals("ui://weather/forecast.html", mapping.tools().get("get_forecast"));
        assertEquals(1, mapping.appOnly().size());
        assertEquals("ui://weather/mcp-app.html", mapping.appOnly().get("refresh_dashboard"));
        assertEquals(List.of("https://api.weather.com"), mapping.csp().connectDomains());
        assertEquals(List.of("https://cdn.jsdelivr.net"), mapping.csp().resourceDomains());
    }

    @Test
    void shouldReturnEmptyUiMappingWhenUiSectionAbsent() throws Exception {
        writeConfigYaml("plain", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        var mapping = registrar.loadUiMapping(mcp("plain", "plain"));

        assertTrue(mapping.tools().isEmpty());
        assertTrue(mapping.appOnly().isEmpty());
        assertEquals(List.of(), mapping.csp().connectDomains());
    }

    @Test
    void shouldIgnoreNonUiSchemeEntries() throws Exception {
        writeConfigYaml("bad-uri", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
                bad_tool: "http://evil.example.com/x.html"
            """);

        var mapping = registrar.loadUiMapping(mcp("bad-uri", "bad-uri"));

        assertEquals(1, mapping.tools().size());
        assertEquals("ui://weather/mcp-app.html", mapping.tools().get("get_weather"));
        assertFalse(mapping.tools().containsKey("bad_tool"));
    }

    // ===== MCP Apps: 自动发现兜底 =====

    @Test
    void shouldDiscoverUiFromToolMetaWhenNotDeclared() throws Exception {
        writeConfigYaml("auto-srv", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        var wrapper = mock(McpClientWrapper.class);
        var metaTool = new McpSchema.Tool("get_time", "", "desc", null, null, null,
            Map.of("ui", Map.of("resourceUri", "ui://get-time/mcp-app.html")));
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(metaTool)));

        registrar.recordRegisteredTools(wrapper, "auto-srv");

        var info = registrar.getToolsByServer("auto-srv").get(0);
        assertEquals("ui://get-time/mcp-app.html", info.uiResourceUri());
        assertEquals("auto", info.uiSource());
    }

    @Test
    void shouldPreferConfigDeclarationOverAutoDiscovery() throws Exception {
        writeConfigYaml("prefer-config", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_time: "ui://custom/time.html"
            """);

        var wrapper = mock(McpClientWrapper.class);
        var metaTool = new McpSchema.Tool("get_time", "", "desc", null, null, null,
            Map.of("ui", Map.of("resourceUri", "ui://get-time/mcp-app.html")));
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(metaTool)));

        var mapping = registrar.loadUiMapping(mcp("prefer-config", "prefer-config"));
        registrar.recordRegisteredTools(wrapper, "prefer-config", mapping);

        var info = registrar.getToolsByServer("prefer-config").get(0);
        assertEquals("ui://custom/time.html", info.uiResourceUri());
        assertEquals("config", info.uiSource());
    }

    @Test
    void shouldNotDiscoverWhenMetaHasNoUi() throws Exception {
        writeConfigYaml("no-ui", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            """);

        var wrapper = mock(McpClientWrapper.class);
        var plainTool = new McpSchema.Tool("echo", "", "desc", null, null, null, null);
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(plainTool)));

        registrar.recordRegisteredTools(wrapper, "no-ui");

        var info = registrar.getToolsByServer("no-ui").get(0);
        assertNull(info.uiResourceUri());
    }

    // ===== MCP Apps: app_only 工具 =====

    @Test
    void shouldHandleAppOnlyToolsWithUiMapping() throws Exception {
        writeConfigYaml("app-only-srv", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            permissions:
              read_only: true
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
              app_only:
                refresh_dashboard: "ui://weather/mcp-app.html"
            """);

        var wrapper = mock(McpClientWrapper.class);
        var tools = List.of(
            new McpSchema.Tool("get_weather", "", "desc", null, null, null, null),
            new McpSchema.Tool("refresh_dashboard", "", "desc", null, null, null, null),
            new McpSchema.Tool("delete_weather", "", "desc", null, null,
                new McpSchema.ToolAnnotations(null, null, true, null, null, null), null)
        );
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(tools));

        var toolkit = mock(Toolkit.class);
        var mapping = registrar.loadUiMapping(mcp("app-only-srv", "app-only-srv"));
        registrar.registerReadOnlyForTest(toolkit, wrapper, "app-only-srv", null, mapping);

        // app_only 工具不注册 Toolkit，但记录 ToolInfo（含 uiResourceUri + appOnly 标记）
        var registered = registrar.getToolsByServer("app-only-srv");
        assertEquals(3, registered.size());
        assertTrue(registrar.isAppOnly("app-only-srv", "refresh_dashboard"));
        assertEquals("ui://weather/mcp-app.html",
            registered.stream().filter(t -> t.name().equals("refresh_dashboard")).findFirst().get().uiResourceUri());
        // read_only server + destructive 工具 → proxy 应拒绝
        assertTrue(registrar.isServerReadOnly("app-only-srv"));
        assertTrue(registrar.isDestructiveHint("app-only-srv", "delete_weather"));
        // 仅 get_weather 与 delete_weather 注册进 Toolkit，app_only 的 refresh_dashboard 不注册
        var captor = org.mockito.ArgumentCaptor.forClass(io.agentscope.core.tool.AgentTool.class);
        org.mockito.Mockito.verify(toolkit, org.mockito.Mockito.times(2))
            .registerTool(captor.capture());
        var registeredNames = captor.getAllValues().stream()
            .map(io.agentscope.core.tool.AgentTool::getName).toList();
        assertTrue(registeredNames.contains("mcp__app-only-srv__get_weather"));
        assertTrue(registeredNames.contains("mcp__app-only-srv__delete_weather"));
        assertFalse(registeredNames.contains("mcp__app-only-srv__refresh_dashboard"));
    }

    // ===== D6 回归：app_only / 子集过滤不应强制只读 =====

    /**
     * 回归（D6）：app_only 与 ActiveMCP 子集过滤此前与 permissions.read_only 共用一条
     * 强制只读的注册路径，只读语义会短路权限系统（HITL ask 被跳过）。
     * 本用例断言：readOnlyHint=false 时，工具注册路径不再把工具标记为只读。
     */
    @Test
    void filteredRegistrationShouldNotForceReadOnlyWhenHintFalse() {
        var wrapper = org.mockito.Mockito.mock(McpClientWrapper.class);
        var tools = List.of(
            new McpSchema.Tool("submit_application", "", "desc", null, null, null, null),
            new McpSchema.Tool("hidden_card_tool", "", "desc", null, null, null, null)
        );
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(tools));

        var mapping = new McpToolRegistrar.UiMapping(
            Map.of(), Map.of("hidden_card_tool", "ui://x/card.html"),
            new McpToolRegistrar.UiCsp(List.of(), List.of()));
        var toolkit = org.mockito.Mockito.mock(Toolkit.class);
        registrar.registerFilteredForTest(toolkit, wrapper, "cards-srv", null, mapping, false, Set.of());

        // app_only 工具仍不注册（隐藏于 LLM），但其余工具以"受权限评估"方式注册（注册名带 mcp__ 前缀）
        var captor = org.mockito.ArgumentCaptor.forClass(io.agentscope.core.tool.AgentTool.class);
        org.mockito.Mockito.verify(toolkit, org.mockito.Mockito.times(1)).registerTool(captor.capture());
        assertEquals("mcp__cards-srv__submit_application", captor.getValue().getName());
        // 非只读注册：checkPermissions 不因 readOnly 短路（返回的 Mono 需要权限评估上下文）
        assertFalse(registrar.isAppOnly("cards-srv", "submit_application"));
        assertTrue(registrar.isAppOnly("cards-srv", "hidden_card_tool"));
    }

    // ===== MCP Apps: resolveToolCallMeta 裸名歧义 =====

    @Test
    void shouldResolveUiRefWhenUniqueUriAcrossServers() throws Exception {
        writeConfigYaml("srv-a", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
            """);
        writeConfigYaml("srv-b", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
            """);

        seedRegisteredToolsWithUi("srv-a", "get_weather", "ui://weather/mcp-app.html");
        seedRegisteredToolsWithUi("srv-b", "get_weather", "ui://weather/mcp-app.html");

        var meta = registrar.resolveToolCallMeta("get_weather");

        assertNotNull(meta);
        assertEquals("ui://weather/mcp-app.html", meta.uiResourceUri());
        assertFalse(meta.directReturn());
    }

    @Test
    void shouldReturnNullOnConflictingUiUris() throws Exception {
        writeConfigYaml("srv-c", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
            """);
        writeConfigYaml("srv-d", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_weather: "ui://stocks/mcp-app.html"
            """);

        seedRegisteredToolsWithUi("srv-c", "get_weather", "ui://weather/mcp-app.html");
        seedRegisteredToolsWithUi("srv-d", "get_weather", "ui://stocks/mcp-app.html");

        assertNull(registrar.resolveToolCallMeta("get_weather"));
    }

    @Test
    void shouldLoadDirectReturnTools() throws Exception {
        writeConfigYaml("order", """
            connection:
              type: streamableHttp
              url: http://localhost:8813/mcp
            direct_return:
              tools:
                - render_confirm_card
                - show_summary
            """);

        assertEquals(Set.of("render_confirm_card", "show_summary"),
            registrar.loadDirectReturnTools(mcp("order", "order")));
    }

    @Test
    void shouldReturnEmptyDirectReturnWhenNotDeclared() throws Exception {
        writeConfigYaml("plain", """
            connection:
              type: streamableHttp
              url: http://localhost:8813/mcp
            """);

        assertTrue(registrar.loadDirectReturnTools(mcp("plain", "plain")).isEmpty());
        assertTrue(registrar.loadDirectReturnTools(mcp("no-such-server", "no-such-server")).isEmpty());
    }

    @Test
    void shouldIgnoreInvalidDirectReturnEntries() throws Exception {
        writeConfigYaml("mixed", """
            connection:
              type: streamableHttp
              url: http://localhost:8813/mcp
            direct_return:
              tools:
                - render_confirm_card
                - render_confirm_card
                - "  "
                - 42
            """);

        assertEquals(Set.of("render_confirm_card"),
            registrar.loadDirectReturnTools(mcp("mixed", "mixed")));
    }

    private java.util.Map<String, io.agentscope.core.tool.AgentTool> registerFiltered(
            String server, List<String> toolNames, McpToolRegistrar.UiMapping uiMapping,
            Map<String, Boolean> activeMcp, Set<String> directReturn) {
        var wrapper = mock(McpClientWrapper.class);
        var tools = toolNames.stream()
            .map(n -> new McpSchema.Tool(n, "", "desc", null, null, null, null))
            .toList();
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.just(tools));
        var toolkit = mock(Toolkit.class);
        registrar.registerFilteredForTest(toolkit, wrapper, server, activeMcp, uiMapping, false, directReturn);
        long skipped = toolNames.stream().filter(name -> uiMapping.appOnly().containsKey(name)
            || (activeMcp != null && Boolean.FALSE.equals(activeMcp.get(name)))).count();
        var captor = org.mockito.ArgumentCaptor.forClass(io.agentscope.core.tool.AgentTool.class);
        org.mockito.Mockito.verify(toolkit, org.mockito.Mockito.times(toolNames.size() - (int) skipped))
            .registerTool(captor.capture());
        var byName = new java.util.LinkedHashMap<String, io.agentscope.core.tool.AgentTool>();
        captor.getAllValues().forEach(tool -> byName.put(tool.getName(), tool));
        return byName;
    }

    @Test
    void shouldRegisterDirectReturnToolWithReturnDirectFlag() {
        var registered = registerFiltered("order", List.of("render_confirm_card", "lookup_order"),
            McpToolRegistrar.UiMapping.empty(), null, Set.of("render_confirm_card"));

        assertTrue(registered.get("mcp__order__render_confirm_card").isReturnDirect());
        assertFalse(registered.get("mcp__order__lookup_order").isReturnDirect());
        assertTrue(registrar.isDirectReturn("mcp__order__render_confirm_card"));
        assertTrue(registrar.isDirectReturn("render_confirm_card"));
        assertFalse(registrar.isDirectReturn("mcp__order__lookup_order"));
        assertFalse(registrar.isDirectReturn("unknown_tool"));
        assertFalse(registrar.isDirectReturn(null));
    }

    @Test
    void shouldExposeDirectReturnOnToolInfo() {
        registerFiltered("order", List.of("render_confirm_card", "lookup_order"),
            McpToolRegistrar.UiMapping.empty(), null, Set.of("render_confirm_card"));

        var infos = registrar.getToolsByServer("order");
        assertTrue(infos.stream().filter(t -> t.name().equals("render_confirm_card")).findFirst().orElseThrow().directReturn());
        assertFalse(infos.stream().filter(t -> t.name().equals("lookup_order")).findFirst().orElseThrow().directReturn());
    }

    @Test
    void shouldKeepDirectReturnRegistrationPermissionEvaluated() {
        var registered = registerFiltered("order", List.of("render_confirm_card"),
            McpToolRegistrar.UiMapping.empty(), null, Set.of("render_confirm_card"));

        var tool = registered.get("mcp__order__render_confirm_card");
        assertFalse(tool.isReadOnly());
        assertEquals("order", ((io.agentscope.core.tool.ToolBase) tool).getMcpName());
    }

    @Test
    void appOnlyShouldWinOverDirectReturn() {
        var mapping = new McpToolRegistrar.UiMapping(Map.of(), Map.of("card_only", "ui://x/card.html"),
            McpToolRegistrar.UiCsp.empty());
        var registered = registerFiltered("cards", List.of("card_only"), mapping, null, Set.of("card_only"));

        assertTrue(registered.isEmpty());
        assertTrue(registrar.isAppOnly("cards", "card_only"));
        assertFalse(registrar.isDirectReturn("mcp__cards__card_only"));
    }

    @Test
    void directReturnShouldHaveNoEffectWhenToolIsNotRegistered() {
        var registered = registerFiltered("order",
            List.of("kept", "disabled_by_subset", "card_only"),
            new McpToolRegistrar.UiMapping(Map.of(), Map.of("card_only", "ui://x/card.html"), McpToolRegistrar.UiCsp.empty()),
            Map.of("disabled_by_subset", false), Set.of("kept", "disabled_by_subset", "card_only", "ghost"));

        assertEquals(Set.of("mcp__order__kept"), registered.keySet());
        assertTrue(registered.get("mcp__order__kept").isReturnDirect());
        assertFalse(registrar.isDirectReturn("mcp__order__disabled_by_subset"));
        assertFalse(registrar.isDirectReturn("mcp__order__ghost"));
    }

    @Test
    void shouldCombineUiAndDirectReturnInToolCallMeta() {
        var mapping = new McpToolRegistrar.UiMapping(Map.of("form_card", "ui://order/form.html"), Map.of(),
            McpToolRegistrar.UiCsp.empty());
        registerFiltered("order", List.of("form_card", "summary", "plain_query"), mapping, null,
            Set.of("form_card", "summary"));

        var form = registrar.resolveToolCallMeta("mcp__order__form_card");
        assertEquals("ui://order/form.html", form.uiResourceUri());
        assertEquals("order", form.uiServer());
        assertTrue(form.directReturn());

        var summary = registrar.resolveToolCallMeta("mcp__order__summary");
        assertNull(summary.uiResourceUri());
        assertNull(summary.uiServer());
        assertTrue(summary.directReturn());

        assertNull(registrar.resolveToolCallMeta("mcp__order__plain_query"));
        assertNull(registrar.resolveToolCallMeta("no_such_tool"));
        assertNull(registrar.resolveToolCallMeta(null));
        assertNull(registrar.resolveToolCallMeta(" "));
    }

    @Test
    void shouldOmitToolCallMetaWhenBareNameDirectReturnConflictsAcrossServers() {
        registerFiltered("orders", List.of("summary"), McpToolRegistrar.UiMapping.empty(), null, Set.of("summary"));
        registerFiltered("billing", List.of("summary"), McpToolRegistrar.UiMapping.empty(), null, Set.of());

        assertNull(registrar.resolveToolCallMeta("summary"));
        assertTrue(registrar.resolveToolCallMeta("mcp__orders__summary").directReturn());
        assertFalse(registrar.isDirectReturn("mcp__billing__summary"));
    }

    @Test
    void shouldKeepUiForBareNameWhenDirectReturnAgreesAcrossServers() {
        var ordersUi = new McpToolRegistrar.UiMapping(Map.of("summary", "ui://orders/summary.html"), Map.of(),
            McpToolRegistrar.UiCsp.empty());
        registerFiltered("orders", List.of("summary"), ordersUi, null, Set.of());
        registerFiltered("billing", List.of("summary"), McpToolRegistrar.UiMapping.empty(), null, Set.of());

        var meta = registrar.resolveToolCallMeta("summary");

        assertEquals("ui://orders/summary.html", meta.uiResourceUri());
        assertEquals("orders", meta.uiServer());
        assertFalse(meta.directReturn());
    }

    @Test
    void shouldOmitToolCallMetaWhenUiServerDiffersAcrossServers() {
        var ordersUi = new McpToolRegistrar.UiMapping(Map.of("summary", "ui://orders/summary.html"), Map.of(),
            McpToolRegistrar.UiCsp.empty());
        var billingUi = new McpToolRegistrar.UiMapping(Map.of("summary", "ui://billing/summary.html"), Map.of(),
            McpToolRegistrar.UiCsp.empty());
        registerFiltered("orders", List.of("summary"), ordersUi, null, Set.of("summary"));
        registerFiltered("billing", List.of("summary"), billingUi, null, Set.of("summary"));

        assertNull(registrar.resolveToolCallMeta("summary"));
    }

    // ===== MCP Apps: /tools 与 proxy 用到的查询 =====

    @Test
    void shouldReturnDeclaredUiResourceUris() throws Exception {
        writeConfigYaml("weather", """
            connection:
              type: sse
              url: http://localhost:8811/sse
            ui:
              tools:
                get_weather: "ui://weather/mcp-app.html"
            """);

        seedRegisteredToolsWithUi("weather", "get_weather", "ui://weather/mcp-app.html");

        var uris = registrar.getUiResourceUris("weather");

        assertEquals(Set.of("ui://weather/mcp-app.html"), uris);
    }

    /** 预置带 ui 元数据的工具缓存 */
    private void seedRegisteredToolsWithUi(String server, String name, String uri) {
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(
            new McpSchema.Tool(name, "", "desc", null, null, null, null))));
        var mapping = new McpToolRegistrar.UiMapping(Map.of(name, uri), Map.of(), McpToolRegistrar.UiCsp.empty());
        registrar.recordRegisteredTools(wrapper, server, mapping);
    }

    /** 预置已注册工具缓存（模拟 registerAll 后的注册结果） */
    private void seedRegisteredTools(String server, String... names) {
        var wrapper = mock(McpClientWrapper.class);
        var tools = java.util.Arrays.stream(names)
            .map(n -> new McpSchema.Tool(n, "", "desc", null, null, null, null))
            .toList();
        when(wrapper.listTools()).thenReturn(Mono.just(tools));
        registrar.recordRegisteredTools(wrapper, server);
    }

    @Test
    void shouldSkipUnreachableServerByDefault() throws Exception {
        // fail-soft：MCP 不可达时 registerAll 不抛异常，agent 可正常启动
        writeConfigYaml("down-svc", """
            connection:
              type: streamableHttp
              url: http://127.0.0.1:1/mcp
              timeout: 1
            """);
        var toolkit = new io.agentscope.core.tool.Toolkit();
        assertDoesNotThrow(() -> registrar.registerAll(toolkit, oafWithServer("down-svc")));
        assertNull(toolkit.getTool("any_tool_from_down_svc"));
    }

    @Test
    void shouldFailFastWhenStartupRequired() throws Exception {
        writeConfigYaml("strict-svc", """
            connection:
              type: streamableHttp
              url: http://127.0.0.1:1/mcp
              timeout: 1

            startup:
              required: true
            """);
        var toolkit = new io.agentscope.core.tool.Toolkit();
        assertThrows(IllegalStateException.class,
            () -> registrar.registerAll(toolkit, oafWithServer("strict-svc")));
    }

    /**
     * issue #494：registerFiltered 与 registerStandard 同受 registerOne 的 fail-soft
     * catch 保护，initialize/listTools 必须带 {@link McpToolRegistrar#RELOAD_BLOCK_TIMEOUT_SECONDS}
     * 上限——否则 TCP half-open 的 MCP server 会无限期卡死 synchronized reload 锁与
     * per-session agent 初始化锁（阻断全部会话创建）。
     */
    @Test
    void registerFilteredShouldTimeOutWhenInitializeHangs() {
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.never());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () ->
            assertThrows(IllegalStateException.class, () ->
                registrar.registerFilteredForTest(new Toolkit(), wrapper, "hang-init-srv",
                    null, McpToolRegistrar.UiMapping.empty(), false, java.util.Set.of())));
    }

    @Test
    void registerFilteredShouldTimeOutWhenListToolsHangs() {
        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        when(wrapper.listTools()).thenReturn(Mono.never());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () ->
            assertThrows(IllegalStateException.class, () ->
                registrar.registerFilteredForTest(new Toolkit(), wrapper, "hang-list-srv",
                    null, McpToolRegistrar.UiMapping.empty(), false, java.util.Set.of())));
    }

    @Test
    void registerFilteredShouldExcludeMcpToolByExactFullNameOnly() {
        var oaf = new OafConfig(
            "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
            "Test agent", "@acme", "MIT",
            List.of(), "helper",
            List.of(), List.of(), List.of(), List.of(),
            List.of("mcp__weather__delete_city", "get_weather"),
            null,
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            null,
            Map.of()
        );
        var holder = new io.agentmanager.framework.config.OafConfigHolder(oaf);
        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            tempDir.toString(),
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain,text/markdown,text/csv,application/pdf", 5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
        var deniedRegistrar = new McpToolRegistrar(props, holder);

        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.initialize()).thenReturn(Mono.empty());
        var getWeather = new McpSchema.Tool("get_weather", "", "Get weather", null, null, null, null);
        var deleteCity = new McpSchema.Tool("delete_city", "", "Delete city", null, null, null, null);
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(getWeather, deleteCity)));

        var toolkit = new Toolkit();
        deniedRegistrar.registerFilteredForTest(toolkit, wrapper, "weather",
            null, McpToolRegistrar.UiMapping.empty(), false, Set.of());

        assertTrue(toolkit.getToolNames().contains("mcp__weather__get_weather"));
        assertFalse(toolkit.getToolNames().contains("mcp__weather__delete_city"));
        assertTrue(deniedRegistrar.getAllRegisteredTools().stream()
            .anyMatch(t -> "mcp__weather__get_weather".equals(t.displayName())));
        assertFalse(deniedRegistrar.getAllRegisteredTools().stream()
            .anyMatch(t -> "mcp__weather__delete_city".equals(t.displayName())));
    }

    @Test
    void registerSyntheticClientShouldRespectDeniedToolsAndReloadUpdates() {
        var oaf = new OafConfig(
            "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
            "Test agent", "@acme", "MIT",
            List.of(), "helper",
            List.of(), List.of(), List.of(), List.of(),
            List.of("mcp__openviking__delete_memory"),
            null,
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            null,
            Map.of()
        );
        var holder = new io.agentmanager.framework.config.OafConfigHolder(oaf);
        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            tempDir.toString(),
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain,text/markdown,text/csv,application/pdf", 5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
        var deniedRegistrar = new McpToolRegistrar(props, holder);

        var wrapper = mock(McpClientWrapper.class);
        when(wrapper.getName()).thenReturn("openviking");
        when(wrapper.initialize()).thenReturn(Mono.empty());
        var searchMem = new McpSchema.Tool("search_memory", "", "Search", null, null, null, null);
        var deleteMem = new McpSchema.Tool("delete_memory", "", "Delete", null, null, null, null);
        when(wrapper.listTools()).thenReturn(Mono.just(List.of(searchMem, deleteMem)));

        var toolkit = new Toolkit();
        deniedRegistrar.registerSyntheticClient(toolkit, mcp("openviking", "openviking"), () -> wrapper);

        assertTrue(toolkit.getToolNames().contains("mcp__openviking__search_memory"));
        assertFalse(toolkit.getToolNames().contains("mcp__openviking__delete_memory"));
        assertFalse(deniedRegistrar.getAllRegisteredTools().stream()
            .anyMatch(t -> "mcp__openviking__delete_memory".equals(t.displayName())));
    }
}
