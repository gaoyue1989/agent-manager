package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.model.OafConfig;
import io.agentmanager.framework.service.McpToolRegistrar.PermissionRuleResult;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;

/**
 * HarnessAgentFactory 装配级测试：RemoteSpawnCaptureMiddleware 必须注册进 builder 链
 * （travel-fulfillment §5.5，RemoteConfirmBridge 在途任务登记唯一入口）——此前曾出现
 * 「中间件类存在但从未注册」的断链（在途登记恒空 → 快照轮询永不生效），此测试为回归锚点。
 *
 * <p>全量构建真实 HarnessAgent（与 AgentScopeConfigTest 的 buildAgentToolNames 同口径打桩：
 * 真实 InMemoryStore 兜底 DistributedStore、mock WorkspaceInitializer/McpToolRegistrar），
 * 经 HarnessAgent 私有 delegate（ReActAgent.getMiddlewares()）断言注册，并进一步断言
 * 中间件持有的就是注入的 RemoteConfirmBridge 实例（防注入断链退化为 null 桥）。
 */
class HarnessAgentFactoryMiddlewareAssemblyTest {

    /** 经 HarnessAgent.delegate 取运行时中间件链（SDK 未暴露，反射读私有字段） */
    private static List<MiddlewareBase> middlewaresOf(HarnessAgent agent) throws Exception {
        var delegateField = HarnessAgent.class.getDeclaredField("delegate");
        delegateField.setAccessible(true);
        var reactAgent = (ReActAgent) delegateField.get(agent);
        return reactAgent.getMiddlewares();
    }

    private HarnessAgent buildAgent(RemoteConfirmBridge bridge,
            java.util.function.Consumer<HarnessAgentFactory> customize) throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("spawn-capture-assembly"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("spawn-capture-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(), bridge, null, null,
            mock(SessionToolScopeService.class));
        customize.accept(factory);
        return factory.build(oaf, store, null, null,
            mock(io.agentmanager.framework.service.ModelCatalog.class), null);
    }

    @Test
    void buildShouldRegisterSpawnCaptureMiddlewareWiredToInjectedBridge() throws Exception {
        var bridge = mock(RemoteConfirmBridge.class);
        var agent = buildAgent(bridge, factory -> { });

        var middlewares = middlewaresOf(agent);
        var capture = middlewares.stream()
            .filter(RemoteSpawnCaptureMiddleware.class::isInstance)
            .map(RemoteSpawnCaptureMiddleware.class::cast)
            .findFirst().orElse(null);
        assertNotNull(capture,
            "RemoteSpawnCaptureMiddleware 必须注册进 builder 链（在途任务登记唯一入口，"
                + "缺失即快照轮询断链）");

        // 注入的桥必须真实接线到中间件（防注册存在但桥为 null/另一实例的退化）
        Field bridgeField = RemoteSpawnCaptureMiddleware.class.getDeclaredField("bridge");
        bridgeField.setAccessible(true);
        assertSame(bridge, bridgeField.get(capture));

        // 同链上保留身份规范化中间件（F10 前置语义），防后续重构静默摘除
        assertTrue(middlewares.stream().anyMatch(RemoteUserIdMiddleware.class::isInstance),
            "RemoteUserIdMiddleware 必须同链保留");
    }

    private static boolean transformsSystemPrompt(MiddlewareBase middleware) {
        try {
            return middleware.getClass()
                .getMethod("onSystemPrompt", io.agentscope.core.agent.Agent.class,
                    io.agentscope.core.agent.RuntimeContext.class, String.class)
                .getDeclaringClass() != MiddlewareBase.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    @Test
    void buildShouldRegisterSessionContextInjectionAsTheLastSystemPromptTransformer() throws Exception {
        var agent = buildAgent(mock(RemoteConfirmBridge.class), factory ->
            org.springframework.test.util.ReflectionTestUtils.setField(
                factory, "sessionContextStore", mock(SessionContextStore.class)));

        var transformers = middlewaresOf(agent).stream()
            .filter(HarnessAgentFactoryMiddlewareAssemblyTest::transformsSystemPrompt).toList();

        assertTrue(transformers.stream().anyMatch(mw -> mw.getClass().getName().startsWith("io.agentscope.")),
            "SDK 自带的系统提示词转换器应在链上，否则尾部断言没有对照面");
        assertEquals(SessionContextInjectionMiddleware.class, transformers.get(transformers.size() - 1).getClass());
    }

    @Test
    void buildShouldRegisterTurnSystemPromptMiddlewareBeforeSessionContextInjection() throws Exception {
        // 断链回归锚点（per-turn systemPrompt 链路装配层）：TurnSystemPromptMiddleware 是把
        // 恢复/本轮消息 metadata.systemPrompt 提取进 RuntimeContext 的唯一入口，漏注册则
        // 入口门控放行的 per-turn 指令静默丢失（ChatStreamController metadata 写入形同虚设）。
        // 注册序 = 执行序（agentscope-core 中间件链不按 order() 数值排序），链位置断言钉死
        // 其先于 SessionContextInjectionMiddleware（会话级注入在后拼接，本轮指令语义不被覆盖）
        var agent = buildAgent(mock(RemoteConfirmBridge.class), factory ->
            org.springframework.test.util.ReflectionTestUtils.setField(
                factory, "sessionContextStore", mock(SessionContextStore.class)));

        var middlewares = middlewaresOf(agent);
        int turn = -1;
        int sci = -1;
        for (int i = 0; i < middlewares.size(); i++) {
            if (middlewares.get(i) instanceof TurnSystemPromptMiddleware) turn = i;
            if (middlewares.get(i) instanceof SessionContextInjectionMiddleware) sci = i;
        }
        assertTrue(turn >= 0,
            "TurnSystemPromptMiddleware 必须注册进 builder 链（per-turn systemPrompt 提取唯一入口）");
        assertTrue(sci >= 0, "前置校验：SessionContextInjectionMiddleware 应在链上（对照面）");
        assertTrue(turn < sci,
            "TurnSystemPromptMiddleware 必须先于 SessionContextInjectionMiddleware（实际 turn="
                + turn + " sci=" + sci + "）");
    }

    @Test
    void buildShouldNestPresetAnswerInsideSessionModelRouting() throws Exception {
        var agent = buildAgent(mock(RemoteConfirmBridge.class), factory -> { });

        var classes = middlewaresOf(agent).stream().map(MiddlewareBase::getClass).toList();
        int routing = classes.indexOf(SessionModelMiddleware.class);
        int preset = classes.indexOf(PresetAnswerMiddleware.class);

        assertTrue(routing >= 0 && preset >= 0, "两个中间件都应注册：" + classes);
        assertTrue(routing < preset, "预置回答须在会话模型路由之内，否则路由会把预置模型换回真实模型：" + classes);
    }

    @Test
    void buildSkipsSessionContextInjectionWhenNoStoreIsWired() throws Exception {
        var agent = buildAgent(mock(RemoteConfirmBridge.class), factory -> { });

        assertTrue(middlewaresOf(agent).stream().noneMatch(SessionContextInjectionMiddleware.class::isInstance));
    }

    // ===== 远程子 agent 声明：映射正确 ≠ 注册进构建产物 =====

    private static final String BOOKING_ENDPOINT =
        "http://booking.agent-platform.svc.cluster.local:8100";

    /** 真实 OafConfig（booking 带远程 endpoint，同 RemoteConfirmBridgeMultiReplicaTest 口径） */
    private static OafConfig oafWithEndpoint(String endpoint) {
        return new OafConfig(
            "trip-lead", "acme", "trip-lead", "1.0.0", "acme/trip-lead",
            "lead", "@acme", "MIT", List.of(), "you are a planner.",
            List.of(), List.of(),
            List.of(new OafConfig.SubAgentConfig("internal", "booking", "1.0.0",
                "订票专员", List.of(), true, endpoint)),
            List.of(), List.of(),
            new OafConfig.ModelConfig("openai", "gpt-4", ""),
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            null, java.util.Map.of());
    }

    /** 组装与首条用例同口径的 factory（WorkspaceInitializer / McpToolRegistrar / DistributedStore 打桩） */
    private HarnessAgentFactory assemblyFactory(String remoteHeadersJson) throws Exception {
        return assemblyFactory(remoteHeadersJson, AgentManagerProperties.HarnessConfig.defaults());
    }

    /** 同口径工厂，但 Harness 运行时参数可指定（用于断言 compaction 等配置真的进了构建产物） */
    private HarnessAgentFactory assemblyFactory(String remoteHeadersJson,
                                                AgentManagerProperties.HarnessConfig harness)
            throws Exception {
        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("remote-subagent-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            harness,
            new AgentManagerProperties.AgentProtocolSettings(
                true, "tok", "", 7, 24, 5, remoteHeadersJson, true, 120, "memory"));
        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("remote-subagent-ws"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(any(OafConfig.class)))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));
        return new HarnessAgentFactory(props, ws, mcp, List.of(),
            mock(RemoteConfirmBridge.class), null, null,
            mock(SessionToolScopeService.class));
    }

    /**
     * 断链回归锚点：{@code buildRemoteSubagentDeclarations} 映射正确并不代表声明进了 agent。
     * 本仓库曾发生「类存在但从未注册」的断链（同 RemoteSpawnCaptureMiddleware 那次），
     * 此处从**构建产物**（getSubagentAgentManager().getDeclaration）反查注册结果。
     */
    @Test
    void remoteSubagentDeclarationShouldBeRegisteredIntoBuiltAgent() throws Exception {
        var oaf = oafWithEndpoint(BOOKING_ENDPOINT);
        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var agent = assemblyFactory("{\"X-Service-Token\":\"tok-1\"}")
            .build(oaf, store, null, null, mock(ModelCatalog.class), null);

        var declared = agent.getSubagentAgentManager().getDeclaration("booking");
        assertTrue(declared.isPresent(),
            "带 endpoint 的 booking 声明必须真的注册进构建产物（断链即 agent_spawn 找不到子 agent）");
        assertEquals(BOOKING_ENDPOINT, declared.get().getUrl());
        assertEquals("tok-1", declared.get().getHeaders().get("X-Service-Token"),
            "AGENT_REMOTE_HEADERS_JSON 必须随声明注册（服务间认证缺失则远程调用被拒）");
    }

    /** endpoint 为空的本地 subagent 不进远程声明面（维持 workspace subagents/*.md 链路） */
    @Test
    void subAgentWithoutEndpointShouldNotRegisterRemoteDeclaration() throws Exception {
        var oaf = oafWithEndpoint("");
        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var agent = assemblyFactory(null)
            .build(oaf, store, null, null, mock(ModelCatalog.class), null);

        assertTrue(agent.getSubagentAgentManager().getDeclaration("booking").isEmpty(),
            "endpoint 为空者不应被注册为远程声明");
    }

    /**
     * token 触发阈值必须真的进入构建产物（MCP 大量返回场景的回归锚点）：
     * 装配层漏调 {@code triggerTokens()} 时 SDK 会退回动态模式/默认值，消息数仍是唯一有效阈值。
     */
    @Test
    void compactionShouldBeWiredWithTokenThresholdFromHarnessSettings() throws Exception {
        var harness = new AgentManagerProperties.HarnessConfig(
            20, 30, 180, 30, true, 10, 8000, 60,
            30, 12345, 4321, 10, true, true, "240000", "", "",
            true, 80000, 2000, true, true, false, 10, 2, 30000L, 600000L, 1800000L);
        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var agent = assemblyFactory(null, harness)
            .build(oafWithEndpoint(""), store, null, null,
                mock(ModelCatalog.class), null);

        var compaction = agent.getCompactionHook();
        assertNotNull(compaction, "compaction 已配置时必须产出 CompactionMiddleware");

        Field configField = CompactionMiddleware.class.getDeclaredField("config");
        configField.setAccessible(true);
        var cfg = (CompactionConfig) configField.get(compaction);
        assertTrue(middlewaresOf(agent).stream().anyMatch(AdaptiveCompactionMiddleware.class::isInstance));
        assertEquals(Integer.MAX_VALUE, cfg.getTriggerTokens());
        assertEquals(4321, cfg.getReserved());
        assertEquals(0, cfg.getTriggerMessages());
    }

    /**
     * 停止链路装配守卫（turn-stop-design §4）：{@link TurnInterruptMiddleware} 是把停止信号
     * 登记进 {@link TurnControlRegistry} 的唯一入口（registry.register 唯一调用点），缺失即
     * stop 静默 no-op（端点仍返 202，watcher 轮询落空）——「类存在但从未注册」的断链形态
     * 本仓库已发生过一次（见类注释 RemoteSpawnCaptureMiddleware 先例）。
     *
     * <p>接线断言为什么不可省：build() 注册点对 turnControlRegistry 字段无 null 守卫（字段为
     * null 时中间件照样进链，运行期 onAgent 判空跳过），仅断言「链上存在实例」防不住接线退化；
     * registry 字段是 @Autowired(required=false) 字段注入（非构造参数），单测直接 new 时恒 null，
     * 须反射置入后再 build。
     */
    @Test
    void buildShouldRegisterTurnInterruptMiddlewareWiredToInjectedRegistry() throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("turn-interrupt-assembly"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("turn-interrupt-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(),
            mock(RemoteConfirmBridge.class), null, null,
            mock(SessionToolScopeService.class));
        // turnControlRegistry 是字段注入（@Autowired(required=false)），单测直接 new 恒 null；
        // 反射置入真实 registry 后 build，才能断言接线（中间件持有的就是注入实例）
        var registry = new TurnControlRegistry();
        Field factoryRegistryField = HarnessAgentFactory.class.getDeclaredField("turnControlRegistry");
        factoryRegistryField.setAccessible(true);
        factoryRegistryField.set(factory, registry);

        var agent = factory.build(oaf, store, null, null,
            mock(io.agentmanager.framework.service.ModelCatalog.class), null);

        var middlewares = middlewaresOf(agent);
        var turnInterrupt = middlewares.stream()
            .filter(TurnInterruptMiddleware.class::isInstance)
            .map(TurnInterruptMiddleware.class::cast)
            .findFirst().orElse(null);
        assertNotNull(turnInterrupt,
            "TurnInterruptMiddleware 必须注册进 builder 链（停止信号登记唯一入口，"
                + "缺失即 POST /threads/{sid}/stop 静默 no-op）");

        // 核心接线断言：中间件持有的必须是注入的 registry 实例（注册点无 null 守卫，
        // 「链上存在实例」不接线也能绿——assertSame 才防得住退化）
        Field registryField = TurnInterruptMiddleware.class.getDeclaredField("registry");
        registryField.setAccessible(true);
        assertSame(registry, registryField.get(turnInterrupt),
            "TurnInterruptMiddleware 必须接线到注入的 TurnControlRegistry（断链即 watcher 轮询落空）");

        // 同链 sessionKeyResolver 共享（build() 内部 new 的同一实例）：turn 级 memo 共享不变量——
        // 若 TurnInterruptMiddleware 拿到独立 resolver，Channel 链路键改写解析分叉会误杀其他会话
        Field skrField = TurnInterruptMiddleware.class.getDeclaredField("sessionKeyResolver");
        skrField.setAccessible(true);
        var skrInTurnInterrupt = skrField.get(turnInterrupt);
        assertNotNull(skrInTurnInterrupt, "sessionKeyResolver 必须接线（缺省回退 ctx.getSessionId() 误杀）");
        var capture = middlewares.stream()
            .filter(RemoteSpawnCaptureMiddleware.class::isInstance)
            .map(RemoteSpawnCaptureMiddleware.class::cast)
            .findFirst().orElse(null);
        if (capture != null) {
            Field captureSkrField = RemoteSpawnCaptureMiddleware.class.getDeclaredField("sessionKeyResolver");
            captureSkrField.setAccessible(true);
            assertSame(skrInTurnInterrupt, captureSkrField.get(capture),
                "同链中间件必须共享同一 SessionKeyResolver 实例（turn 级 memo 共享）");
        }

        // order=3：最外层先于任何可能短路的中间件完成登记
        assertEquals(3, turnInterrupt.order());
    }

    /**
     * 断链回归锚点（工具调用观测）：{@link ToolCallObservabilityMiddleware} 是审计
     * 单一写点 + 指标计数的唯一执行点（controller 侧写点已移除），缺失即全链路
     * tool_audit_log 停写、指标归零。
     */
    @Test
    void buildShouldRegisterToolCallObservabilityMiddleware() throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("tool-obs-assembly"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("tool-obs-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(),
            mock(RemoteConfirmBridge.class), null, null,
            mock(SessionToolScopeService.class));
        var agent = factory.build(oaf, store, null, null,
            mock(io.agentmanager.framework.service.ModelCatalog.class), null);

        var middlewares = middlewaresOf(agent);
        assertTrue(middlewares.stream().anyMatch(ToolCallObservabilityMiddleware.class::isInstance),
            "ToolCallObservabilityMiddleware 必须注册进 builder 链（审计单一写点 + 指标计数）");

        // 位置语义：必须排在 ToolFilterMiddleware / ProtocolDenyRulesMiddleware 之后（更内层）
        // ——被过滤/DENY 短路的调用不得计入（先注册者更外层）
        int filterIdx = -1;
        int denyIdx = -1;
        int obsIdx = -1;
        for (int i = 0; i < middlewares.size(); i++) {
            var mw = middlewares.get(i);
            if (mw instanceof ToolFilterMiddleware) filterIdx = i;
            if (mw instanceof io.agentmanager.framework.service.protocol.ProtocolDenyRulesMiddleware) denyIdx = i;
            if (mw instanceof ToolCallObservabilityMiddleware) obsIdx = i;
        }
        assertTrue(obsIdx > filterIdx && obsIdx > denyIdx,
            "观测中间件必须位于工具过滤链内侧（实际 filter=" + filterIdx + " deny=" + denyIdx
                + " obs=" + obsIdx + "）");
    }

    /**
     * 基数封顶名单接线回归锚点（issue #485）：观测中间件的 registeredToolNames 供给在
     * agent build 完成后必须解析出运行期 toolkit 的真实名单（含 Harness 内置工具）。
     * HarnessAgent.Builder.build() 首步 toolkit.copy()，23 个内置工具只注册进拷贝后的
     * agent.getToolkit()，build 前实例永远不含它们——供给若绑在 build 前 toolkit 上，
     * read_file/execute 等内置工具调用会被全部折叠进 tool="__unknown__"（封顶把已知
     * 内置工具也误杀，ByTool 面板对内置工具完全失真）。
     */
    @Test
    void toolObservabilityRegisteredNamesMustCoverBuiltinToolsAfterBuild() throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("tool-obs-names"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("tool-obs-names-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(),
            mock(RemoteConfirmBridge.class), null, null,
            mock(SessionToolScopeService.class));
        var agent = factory.build(oaf, store, null, null,
            mock(io.agentmanager.framework.service.ModelCatalog.class), null);

        var obs = middlewaresOf(agent).stream()
            .filter(ToolCallObservabilityMiddleware.class::isInstance)
            .map(ToolCallObservabilityMiddleware.class::cast)
            .findFirst().orElseThrow();
        Field namesField = ToolCallObservabilityMiddleware.class.getDeclaredField("registeredToolNames");
        namesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var supplier = (java.util.function.Supplier<java.util.Set<String>>) namesField.get(obs);

        var runtimeNames = agent.getToolkit().getToolNames();
        for (String builtin : List.of("read_file", "write_file", "edit_file", "list_files",
                "web_fetch", "grep_files", "load_skill_through_path")) {
            assertTrue(runtimeNames.contains(builtin),
                "前置校验：SDK 内置工具 " + builtin + " 应在运行期 toolkit（SDK 升级漂移时同步更新本清单）");
        }

        var supplied = supplier.get();
        assertNotNull(supplied, "registeredToolNames 供给必须可用");
        assertTrue(supplied.containsAll(runtimeNames),
            "build 后名单供给必须覆盖运行期 toolkit 全部工具（含内置）；缺失: "
                + new java.util.TreeSet<>(new java.util.HashSet<>(runtimeNames)).stream()
                    .filter(n -> !supplied.contains(n)).toList());
    }


    @Test
    void skillFilterMiddlewareMustComeBeforeDisabledMiddleware() throws Exception {
        // session-skill-list-design §4 顺序约束：本轮白名单先立，禁用中间件再以
        // existing.overlay(disable(...)) 从中剔除——顺序颠倒会让禁用集丢失或白名单被冲掉
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("skill-filter-assembly"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("skill-filter-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(),
            mock(RemoteConfirmBridge.class), mock(UserSkillService.class),
            mock(SkillManageService.class), mock(SessionToolScopeService.class));
        var agent = factory.build(oaf, store, null, null,
            mock(io.agentmanager.framework.service.ModelCatalog.class), null);

        var middlewares = middlewaresOf(agent);
        int filterIdx = -1;
        int disabledIdx = -1;
        for (int i = 0; i < middlewares.size(); i++) {
            var mw = middlewares.get(i);
            if (mw instanceof SkillFilterMiddleware) filterIdx = i;
            if (mw instanceof SkillDisabledFilterMiddleware) disabledIdx = i;
        }
        assertTrue(filterIdx >= 0, "SkillFilterMiddleware 必须注册进 builder 链");
        assertTrue(disabledIdx >= 0, "SkillDisabledFilterMiddleware 必须注册进 builder 链");
        assertTrue(filterIdx < disabledIdx,
            "技能白名单中间件必须排在禁用中间件之前（实际 " + filterIdx + " vs " + disabledIdx + "）");
    }

    @Test
    void toolFilterMiddlewareMustBeRegisteredIntoBuiltAgent() throws Exception {
        // session-tool-list-design §6：ToolFilterMiddleware 必须注册进 builder 链
        //（onReasoning 收敛 + onActing 兜底 DENY；缺失即 tools 白名单静默失效——
        // 本仓库已发生过两次「类存在但从未注册」的断链形态，此测试为回归锚点）
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("tool-filter-assembly"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            java.nio.file.Files.createTempDirectory("tool-filter-config").toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(),
            mock(RemoteConfirmBridge.class), mock(UserSkillService.class),
            mock(SkillManageService.class), mock(SessionToolScopeService.class));
        var agent = factory.build(oaf, store, null, null,
            mock(io.agentmanager.framework.service.ModelCatalog.class), null);

        var middlewares = middlewaresOf(agent);
        var toolFilter = middlewares.stream()
            .filter(ToolFilterMiddleware.class::isInstance)
            .map(ToolFilterMiddleware.class::cast)
            .findFirst().orElse(null);
        assertNotNull(toolFilter,
            "ToolFilterMiddleware 必须注册进 builder 链（tools 白名单收敛唯一执行点）");

        // 接线断言：中间件持有的必须是注入的 SessionToolScopeService 实例（三处同源不变量）
        Field scopeField = ToolFilterMiddleware.class.getDeclaredField("scopeService");
        scopeField.setAccessible(true);
        assertNotNull(scopeField.get(toolFilter),
            "ToolFilterMiddleware 必须接线到 SessionToolScopeService（与 /tools 查询同源）");
    }

    @Test
    void toolResultEvictionShouldRespectHarnessConfigAndReadFileDeny() throws Exception {
        var customHarness = new AgentManagerProperties.HarnessConfig(
            20, 30, 180, 30, true, 10, 8000, 60,
            30, 80000, 20000, 10, true, true, "240000", "", "",
            true, 45000, 2500, false, false, false, 10, 2, 30000L, 600000L, 1800000L);
        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var agent = assemblyFactory(null, customHarness)
            .build(oafWithEndpoint(""), store, null, null,
                mock(ModelCatalog.class), null);

        var evictionMw = middlewaresOf(agent).stream()
            .filter(m -> m.getClass().getSimpleName().contains("ToolResultEviction"))
            .findFirst().orElse(null);
        assertNotNull(evictionMw);
        Field cfgField = evictionMw.getClass().getDeclaredField("config");
        cfgField.setAccessible(true);
        var evCfg = (io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig) cfgField.get(evictionMw);
        assertEquals(45000, evCfg.getMaxResultChars());
        assertEquals(2500, evCfg.getPreviewChars());

        var tools = agent.getToolkit().getToolNames();
        org.junit.jupiter.api.Assertions.assertFalse(tools.contains("plan_enter"));
        org.junit.jupiter.api.Assertions.assertFalse(tools.contains("plan_write"));
        org.junit.jupiter.api.Assertions.assertFalse(tools.contains("plan_exit"));
        org.junit.jupiter.api.Assertions.assertFalse(tools.contains("skill_manage"));

        var readFileDeniedOaf = new OafConfig(
            "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
            "Test agent", "@acme", "MIT",
            List.of("test"), "You are a test agent.",
            List.of(), List.of(), List.of(), List.of(), List.of("read_file"),
            new OafConfig.ModelConfig("openai", "gpt-4", ""),
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            new OafConfig.MemoryConfig("editable", java.util.Map.of()),
            java.util.Map.of()
        );
        var agentDenied = assemblyFactory(null, AgentManagerProperties.HarnessConfig.defaults())
            .build(readFileDeniedOaf, store, null, null,
                mock(ModelCatalog.class), null);
        assertTrue(middlewaresOf(agentDenied).stream()
            .noneMatch(m -> m.getClass().getSimpleName().contains("ToolResultEviction")));

        var disabledHarness = new AgentManagerProperties.HarnessConfig(
            20, 30, 180, 30, true, 10, 8000, 60,
            30, 80000, 20000, 10, true, true, "240000", "", "",
            false, 80000, 2000, true, true, false, 10, 2, 30000L, 600000L, 1800000L);
        var agentDisabled = assemblyFactory(null, disabledHarness)
            .build(oafWithEndpoint(""), store, null, null,
                mock(ModelCatalog.class), null);
        assertTrue(middlewaresOf(agentDisabled).stream()
            .noneMatch(m -> m.getClass().getSimpleName().contains("ToolResultEviction")));
    }

    @Test
    void webSearchShouldBeDisabledByDefaultAndToggleableViaHarnessConfig() throws Exception {
        assertFalse(AgentManagerProperties.HarnessConfig.defaults().webSearchEnabled());

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var defaultAgent = assemblyFactory(null, AgentManagerProperties.HarnessConfig.defaults())
            .build(oafWithEndpoint(""), store, null, null,
                mock(ModelCatalog.class), null);
        var defaultNames = defaultAgent.getToolkit().getToolNames();
        assertFalse(defaultNames.contains("web_search"));
        assertTrue(defaultNames.contains("web_fetch"));

        var enabledHarness = new AgentManagerProperties.HarnessConfig(
            20, 30, 180, 30, true, 10, 8000, 60,
            30, 80000, 20000, 10, true, true, "240000", "", "",
            true, 80000, 2000, true, true, true, 10, 2, 30000L, 600000L, 1800000L);
        var enabledAgent = assemblyFactory(null, enabledHarness)
            .build(oafWithEndpoint(""), store, null, null,
                mock(ModelCatalog.class), null);
        var enabledNames = enabledAgent.getToolkit().getToolNames();
        assertTrue(enabledNames.contains("web_search"));
        assertTrue(enabledNames.contains("web_fetch"));

        var oafWithDeny = mock(OafConfig.class);
        when(oafWithDeny.name()).thenReturn("test-agent");
        when(oafWithDeny.systemPrompt()).thenReturn("prompt");
        when(oafWithDeny.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));
        when(oafWithDeny.deniedTools()).thenReturn(List.of("web_fetch"));
        var mergedDenyAgent = assemblyFactory(null, AgentManagerProperties.HarnessConfig.defaults())
            .build(oafWithDeny, store, null, null,
                mock(ModelCatalog.class), null);
        var mergedNames = mergedDenyAgent.getToolkit().getToolNames();
        assertFalse(mergedNames.contains("web_search"));
        assertFalse(mergedNames.contains("web_fetch"));

        var oafDenyWebSearch = mock(OafConfig.class);
        when(oafDenyWebSearch.name()).thenReturn("test-agent");
        when(oafDenyWebSearch.systemPrompt()).thenReturn("prompt");
        when(oafDenyWebSearch.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));
        when(oafDenyWebSearch.deniedTools()).thenReturn(List.of("web_search"));
        var explicitDenyAgent = assemblyFactory(null, enabledHarness)
            .build(oafDenyWebSearch, store, null, null,
                mock(ModelCatalog.class), null);
        assertFalse(explicitDenyAgent.getToolkit().getToolNames().contains("web_search"));
    }

    @Test
    void buildShouldRegisterDeniedToolsMiddlewareAndSuppressSkillsWhenLoadSkillDenied() throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));
        when(oaf.deniedTools()).thenReturn(List.of("load_skill_through_path"));

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var configDir = java.nio.file.Files.createTempDirectory("denied-skill-config");
        var skillsDir = configDir.resolve("skills").resolve("demo");
        java.nio.file.Files.createDirectories(skillsDir);
        java.nio.file.Files.writeString(skillsDir.resolve("SKILL.md"), "---\nname: demo\ndescription: d\n---\nbody");

        var ws = mock(WorkspaceInitializer.class);
        when(ws.initialize(any(java.nio.file.Path.class), any(OafConfig.class)))
            .thenReturn(java.nio.file.Files.createTempDirectory("denied-skill-ws"));
        var mcp = mock(McpToolRegistrar.class);
        when(mcp.collectPermissionRules(oaf))
            .thenReturn(new PermissionRuleResult(
                io.agentscope.core.permission.PermissionMode.DEFAULT,
                java.util.Map.of(), java.util.Set.of()));

        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig(
                "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig(
                "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "u", "p", "agent_manager_test"),
            configDir.toString(),
            "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                "image/*,text/plain,text/markdown,text/csv,application/pdf",
                5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults(),
            AgentManagerProperties.AgentProtocolSettings.defaults());

        var factory = new HarnessAgentFactory(props, ws, mcp, List.of(), mock(RemoteConfirmBridge.class),
            null, null, mock(SessionToolScopeService.class));
        var agent = factory.build(oaf, store, null, null, mock(ModelCatalog.class), null);

        var middlewares = middlewaresOf(agent);
        int deniedIdx = -1;
        int obsIdx = -1;
        for (int i = 0; i < middlewares.size(); i++) {
            if (middlewares.get(i) instanceof DeniedToolsMiddleware) deniedIdx = i;
            if (middlewares.get(i) instanceof ToolCallObservabilityMiddleware) obsIdx = i;
        }
        assertTrue(deniedIdx >= 0);
        assertTrue(obsIdx >= 0 && deniedIdx < obsIdx);
        assertTrue(middlewares.stream()
            .noneMatch(io.agentscope.harness.agent.middleware.HarnessSkillMiddleware.class::isInstance));
        assertFalse(agent.getToolkit().getToolNames().contains("load_skill_through_path"));
    }

    @Test
    void buildShouldSkipDeniedToolsMiddlewareWhenEffectiveDeniedToolsEmpty() throws Exception {
        var oaf = mock(OafConfig.class);
        when(oaf.name()).thenReturn("test-agent");
        when(oaf.systemPrompt()).thenReturn("prompt");
        when(oaf.runtimeConfig()).thenReturn(new OafConfig.RuntimeConfig(
            0.7, 4096, false, "default", java.util.Map.of()));
        when(oaf.deniedTools()).thenReturn(List.of());

        var store = mock(DistributedStore.class);
        when(store.baseStore())
            .thenReturn(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore());
        when(store.agentStateStore())
            .thenReturn(mock(io.agentscope.core.state.AgentStateStore.class));

        var enabledWebSearch = new AgentManagerProperties.HarnessConfig(
            20, 30, 180, 30, true, 10, 8000, 60,
            30, 80000, 20000, 10, true, true, "240000", "", "",
            true, 80000, 2000, true, true, true, 10, 2, 30000L, 600000L, 1800000L);

        var agent = assemblyFactory(null, enabledWebSearch)
            .build(oaf, store, null, null, mock(ModelCatalog.class), null);

        assertTrue(middlewaresOf(agent).stream().noneMatch(DeniedToolsMiddleware.class::isInstance));
    }
}
