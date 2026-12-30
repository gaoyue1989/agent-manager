package io.agentmanager.framework.service;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.OafConfigHolder;
import io.agentmanager.framework.model.OafConfig;
import io.agentmanager.framework.sandbox.opensandbox.OpenSandboxFilesystemSpec;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.subagent.RemoteAskPolicy;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.protocol.RemoteStreamDetail;

/**
 * HarnessAgent 构建工厂：AgentScopeConfig 启动装配与 OafReloadService 整包重建共用。
 *
 * <p>主体自 AgentScopeConfig.harnessAgent(...) 原样提取（行为不变）：
 * 启动路径经 AgentScopeConfig 委托调用保持兼容，reload 路径直接调用本工厂重建 agent。
 * 构建为纯函数式：传入当前配置与依赖，返回全新 HarnessAgent；失败时抛异常、
 * 不触碰任何既有 agent 状态（回滚语义由调用方保证）。
 */
@Service
public class HarnessAgentFactory {
    private static final Logger log = LoggerFactory.getLogger(HarnessAgentFactory.class);

    /**
     * Harness 内置工具注册名白名单（仅权限系统启用时生效，用于生成自带工具 ALLOW 规则）。
     * 来源：agentscope-harness 2.0.0 jar（javap 提取 @Tool name / AgentTool 实现名），
     * 与当前 builder 开关（enablePlanMode / enableSkillManageTool(true)）对齐。
     * 注意：ShellExecuteTool 的 @Tool 注解无显式 name，注册名取方法名 "execute"
     * （AGENTS.md 记载的 shell_execute 已失效）。
     * 构建后会与实际 getToolNames() 差集校验（verifyToolCoverage），SDK 升级漂移时打 ERROR 日志。
     */
    public static final Set<String> BUILT_IN_TOOL_NAMES = Set.of(
        // 文件系统 (FilesystemTool)
        "read_file", "write_file", "edit_file", "list_files", "glob_files", "grep_files",
        // 记忆 (MemorySearchTool / MemoryGetTool / MemorySaveTool)
        "memory_search", "memory_get", "memory_save",
        // 会话 (SessionSearchTool)
        "session_search", "session_list", "session_history",
        // Shell (ShellExecuteTool，方法名 execute)
        "execute",
        // Plan Mode (PlanModeTools)
        "plan_enter", "plan_write", "plan_exit",
        // 技能 (SkillManageTool / ProposeSkillTool)
        "skill_manage", "propose_skill",
        // 子 Agent (AgentSpawnTool)
        "agent_spawn", "agent_send", "agent_list",
        // 异步任务 (TaskTool / WaitAsyncResultsTool)
        "task_list", "task_output", "task_cancel", "wait_async_results",
        // 网络 (WebTool，SDK 2.0.3 实测注册；缺口径会在 DEFAULT 模式触发未覆盖 ASK——
        // order-fulfillment demo 实证，verifyToolCoverage 报 coverage gap)
        "web_fetch", "web_search",
        // 技能加载（HarnessSkillMiddleware 注册的按路径加载工具）
        "load_skill_through_path",
        // 动态子 Agent 生成（未启用时不注册，白名单冗余无害）
        "agent_generate"
    );

    private final AgentManagerProperties props;
    private final WorkspaceInitializer workspaceInitializer;
    private final McpToolRegistrar mcpToolRegistrar;
    private final List<io.agentmanager.framework.tool.CustomTool> customTools;
    private final RemoteConfirmBridge remoteConfirmBridge;
    /** 技能禁用过滤中间件依赖（L2 包内禁用集 + L4 个人禁用） */
    private final SkillManageService skillManageService;
    private final UserSkillService userSkillService;
    /** 会话级工具三分类/名单解析（ToolFilterMiddleware 与 /tools 查询共用，session-tool-list-design §4.1） */
    private final SessionToolScopeService sessionToolScopeService;

    /**
     * 会话消息轨归档存储：装配回合起始用户输入归档中间件（{@link TurnInputArchiveMiddleware}，
     * 让 /history 在 turn 执行中即可见用户提问）。字段注入而非 build 参数——避免改动
     * build(...) 的全部调用点。
     */
    @Autowired(required = false)
    private io.agentmanager.framework.service.SessionMessageStore sessionMessageStore;

    /** 历史归档开关（AGENT_HISTORY_ARCHIVE_ENABLED）：关闭时不装配回合起始归档（无消费方） */
    @Autowired(required = false)
    private io.agentmanager.framework.config.HistoryConfig historyConfig;

    /**
     * 停止信号投递路由（POST /threads/{sessionId}/stop）：字段注入而非构造参数——
     * 避免改动 build(...) 的全部调用点与既有按位构造测试。未注入（单测/嵌入式）时
     * 不装配中间件，停止能力退化为不可用（端点仍可用，只是无法投递）。
     */
    @Autowired(required = false)
    private TurnControlRegistry turnControlRegistry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TurnStopWatcher turnStopWatcher;

    /** OpenViking 记忆供给配置（agent.viking.*；未注册/未启用时 null → local 现状） */
    @Autowired(required = false)
    private io.agentmanager.framework.config.VikingConfig vikingConfig;

    /** OpenViking 记忆客户端（VikingConfig 未启用时 bean 为 null → 注入落空） */
    @Autowired(required = false)
    private VikingMemoryClient vikingMemoryClient;

    /** 工具调用审计存储（观测中间件写点依赖；单测直接 new 时恒 null → 不装配观测中间件） */
    @Autowired(required = false)
    private ToolAuditStore toolAuditStore;

    /** Micrometer 注册表（actuator 自动装配；缺失时观测中间件退化为仅审计） */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider;

    /** 浏览器控制权服务（agent.browser.enabled=true 时装配；关闭时 null → 不装闸门） */
    @Autowired(required = false)
    private io.agentmanager.framework.browser.BrowserControlService browserControlService;

    @Autowired(required = false)
    private io.agentmanager.framework.config.GuardConfig guardConfig;

    @Autowired(required = false)
    private io.agentmanager.framework.guard.MissingToolJudgeClient missingToolJudgeClient;

    @Autowired(required = false)
    private io.agentmanager.framework.guard.GuardJudgeLogStore guardJudgeLogStore;

    @Autowired(required = false)
    private SessionContextStore sessionContextStore;

    @Autowired(required = false)
    private io.agentmanager.framework.config.StageProgressConfig stageProgressConfig;

    public HarnessAgentFactory(
        AgentManagerProperties props,
        WorkspaceInitializer workspaceInitializer,
        McpToolRegistrar mcpToolRegistrar,
        List<io.agentmanager.framework.tool.CustomTool> customTools,
        // @Lazy 破 bean 环：Factory → RemoteConfirmBridge → AgentRuntimeService（@Bean）
        // → HarnessAgent（@Bean）→ Factory。代理在首次 spawn 抓取时才解析目标——
        // 发生在 context refresh 之后的运行期，启动期不触发环上的任何创建
        @Lazy RemoteConfirmBridge remoteConfirmBridge,
        // @Lazy 破环：UserSkillService 依赖 OafConfig bean，直接注入会把 Factory 挂到
        // OafConfig/HarnessAgent 装配链上；代理延迟到运行期解析，启动期零影响
        @Lazy UserSkillService userSkillService,
        SkillManageService skillManageService,
        SessionToolScopeService sessionToolScopeService
    ) {
        this.props = props;
        this.workspaceInitializer = workspaceInitializer;
        this.mcpToolRegistrar = mcpToolRegistrar;
        this.customTools = customTools;
        this.remoteConfirmBridge = remoteConfirmBridge;
        this.userSkillService = userSkillService;
        this.skillManageService = skillManageService;
        this.sessionToolScopeService = sessionToolScopeService;
    }

    /**
     * 构建全新 HarnessAgent。
     *
     * @param oafConfig       本次构建使用的 OAF 配置（reload 时为新解析实例）
     * @param distributedStore 共享存储（启动与 reload 用同一实例）
     * @param uiContextStore  UI 上下文存储
     * @param sessionUserStore 会话用户存储
     * @param sandboxSpec     沙箱 spec（未启用时 null，走 RemoteFilesystemSpec）
     */
    public HarnessAgent build(
        OafConfig oafConfig,
        DistributedStore distributedStore,
        UiContextStore uiContextStore,
        SessionUserStore sessionUserStore,
        io.agentmanager.framework.service.ModelCatalog modelCatalog,
        @Autowired(required = false) OpenSandboxFilesystemSpec sandboxSpec
    ) {
        var llm = props.llm();
        var harness = props.harness() != null ? props.harness() : AgentManagerProperties.HarnessConfig.defaults();

        try {
            var workspacePath = workspaceInitializer.initialize(
                Path.of(props.resolvedWorkspaceBaseDir()), oafConfig);

            var model = io.agentmanager.framework.config.ChatModelFactory.buildModel(llm, harness);

            // P0: 包装主 model，400 错误时打印请求体 JSON 诊断（排查 Higress 网关注入问题）
            var loggingModel = new io.agentmanager.framework.service.RequestBodyLoggingModelWrapper(model, modelCatalog != null ? () -> modelCatalog.resolveDefault().orElse(model) : null);

            // 备用模型：统一由 SessionModelMiddleware 在每次模型调用时动态解析并包裹
            // （ModelCatalog.resolveFallback：DB 配置 > LLM_FALLBACK_MODEL_ID），
            // 因此这里不再构建期调用 SDK 原生 fallbackModel()，避免双重包裹。

            // P1: 包装 compaction 内部 LLM 调用追踪
            // 不设置 .model() 时 harness 回退使用主 model（无 trace），设置包装后行为不变且带 span
            // （memoryModel 的构造移入下方 memoryEnabled 分支：记忆关闭时不构造）
            String envCompactionModel = System.getenv("AGENT_COMPACTION_MODEL_ID");
            String compactionModelOverride = (envCompactionModel != null && !envCompactionModel.isBlank())
                ? envCompactionModel : harness.compactionModelId();
            String compactionModelId = (compactionModelOverride != null && !compactionModelOverride.isBlank())
                ? compactionModelOverride.trim() : llm.modelId();
            var compactionLlm = new AgentManagerProperties.LLMConfig(
                llm.apiKey(),
                compactionModelId,
                llm.baseUrl(),
                llm.provider(),
                0.15,
                Math.min(llm.maxTokens() > 0 ? llm.maxTokens() : 2048, 2048),
                llm.timeout(),
                false,
                llm.contextLength(),
                null,
                llm.frequencyPenalty()
            );
            var compactionBase = new io.agentmanager.framework.service.RequestBodyLoggingModelWrapper(
                io.agentmanager.framework.config.ChatModelFactory.buildModel(compactionLlm, harness));
            var compactionModel = new io.agentmanager.framework.service.TracingModelWrapper(compactionBase, "compaction");

            // 自定义 Toolkit：注册自定义工具 + MCP 工具（Harness 工具由框架自动注册）
            var toolkit = new io.agentscope.core.tool.Toolkit();
            // 可见性控制（5.2）：deniedTools 命中的自定义工具不注册（类粒度，任一 @Tool 命中即整体跳过）
            var customToolNames = new HashSet<String>();
            for (var tool : customTools) {
                var names = toolToolNames(tool);
                if (oafConfig.hasDeniedTools()
                        && names.stream().anyMatch(oafConfig.deniedTools()::contains)) {
                    log.info("Custom tool(s) {} excluded by deniedTools", names);
                    continue;
                }
                toolkit.registerTool(tool);
                customToolNames.addAll(names);
                log.info("Custom tool registered: {}", names);
            }
            mcpToolRegistrar.registerAll(toolkit, oafConfig);

            // 业务规范键解析（RuntimeContext → 规范会话/用户）：Channel 链路下 ctx.sessionId
            // 是全进程共享的网关 gw-hash、ctx.userId 是 peer，不翻译会让 LLM 记录与 span
            // 属性都记成运行时路由键——前者按 sid 查不到（issue #44），后者按会话过滤失效
            var sessionKeyResolver = new SessionKeyResolver(sessionUserStore, oafConfig.slug());

            // 运行期 toolkit 引用（issue #485）：初始为 build 前实例（自定义 + MCP），build()
            // 完成后切换到 agent.getToolkit()（Harness 在 copy 后才注册内置工具，原实例永远
            // 不含它们；watchdog 补偿注册 MCP 工具也写在运行期实例上）——观测中间件的基数
            // 封顶名单经下方 lambda 每次计数时实时读取该引用
            var activeToolkit = new java.util.concurrent.atomic.AtomicReference<>(toolkit);

            // OpenViking 记忆供给分支（openviking-memory-integration-design §11.1）：
            // AGENT_MEMORY_PROVIDER=openviking 且配置齐备时接管记忆——SDK 文件记忆全关
            // （与 memory-enabled=false 同款双关），换为 VikingMemoryClient 链路
            // （首推理注入中间件 + memory_* 工具桥 + 会话归档装饰器[装配在 distributedStore]）
            // 必须先于权限上下文装配（issue #415）：合成 MCP server openviking 在此注册，
            // collectPermissionRules 才能把包内 mcp-configs/openviking/config.yaml 的
            // permissions.tools 翻译进规则、mcpNames 才覆盖 mcp__openviking__*（否则 ask/deny
            // 规则被静默丢弃、verifyToolCoverage 误报 gap）
            var vikingMemory = harness.memoryEnabled()
                && vikingConfig != null && vikingConfig.enabled() && vikingMemoryClient != null;
            if (vikingMemory) {
                // ① memory_* 工具桥（同名替代 SDK 内置，模型侧工具面不变；权限无需额外
                // 规则——三个名字均在 BUILT_IN_TOOL_NAMES 静态白名单内，自动 ALLOW 且
                // verifyToolCoverage 天然覆盖）
                var vikingTools = new io.agentmanager.framework.tool.VikingMemoryTools(
                    vikingMemoryClient, sessionKeyResolver, vikingConfig);
                toolkit.registerTool(vikingTools);
                log.info("OpenViking memory tools registered (provider=openviking)");
                // ② OVK_MCP_SHARED_CONTEXT=true：注入合成 MCP server openviking（服务身份
                // 连接，account 共享 resources/skills 与 rule_search 等；per-user 记忆不走 MCP）
                if (vikingConfig.mcpSharedContext()) {
                    registerVikingSharedContextMcp(toolkit, oafConfig);
                }
            }

            // HITL 权限上下文装配（MCP-only）：仅 MCP tools 规则或 require_confirmation 存在时启用
            var permCfg = mcpToolRegistrar.collectPermissionRules(oafConfig);
            var permissionContext = buildPermissionContext(oafConfig, permCfg, customToolNames);

            var builder = HarnessAgent.builder()
                .name(oafConfig.name())
                .sysPrompt(deduplicatedSysPrompt(oafConfig))
                .model(loggingModel)
                .toolkit(toolkit)
                // ReAct 推理最大轮次：SDK 默认 10 轮不足以支撑"生成 OAF 部署包"等
                // 长流程（撰写→校验→修正→打包→登记→汇报），默认放宽至 20 轮（AGENT_REACT_MAX_ITERS 可调）
                .maxIters(harness.maxIters())
                // 注意：会话模型路由必须最先注册（最外层）——先替换 model 再进链，
                // 下游 LLM 记录/span/实际调用看到的都是会话生效模型
                .middleware(new io.agentmanager.framework.service.SessionModelMiddleware(
                    sessionUserStore, modelCatalog))
                .middleware(new io.agentmanager.framework.guard.ModelOutputLoopGuardMiddleware(
                    guardConfig != null ? guardConfig.effectiveLoop() : null,
                    meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null))
                .middleware(new PresetAnswerMiddleware())
                // OTel 链路追踪（SDK 内置，创建 span，order=1 默认值）
                .middleware(new io.agentscope.core.tracing.OtelTracingMiddleware())
                // 模型实际输入/输出补录到 chat span（gen_ai.input/output.messages）
                .middleware(new io.agentmanager.framework.service.ModelIoTracingMiddleware())
                // 工具调用名称/描述/入参/出参补录到 execute_tool span
                .middleware(new io.agentmanager.framework.service.ToolCallTracingMiddleware())
                // 框架级属性补充（userId/sessionId/tenant，order=0，覆盖 onAgent/onModelCall/onActing）
                .middleware(new io.agentmanager.framework.service.FrameworkTracingMiddleware(
                    oafConfig.slug(), sessionKeyResolver))
                // ReAct 推理轮次 span（order=0，覆盖 onReasoning）
                .middleware(new io.agentmanager.framework.service.ReasoningTracingMiddleware())
                // ToolUseBlock 完整性校验（vLLM/Qwen3 流式输出畸形 tool call 防御）
                .middleware(new io.agentmanager.framework.guard.MissingToolCallGuardMiddleware(
                    guardConfig != null ? guardConfig.effectiveMissingTool() : null,
                    missingToolJudgeClient,
                    meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null,
                    guardJudgeLogStore,
                    sessionKeyResolver))
                .middleware(new ToolCallValidationMiddleware())
                .middleware(new io.agentmanager.framework.guard.ToolCallLoopGuardMiddleware(
                    guardConfig != null ? guardConfig.effectiveLoop() : null,
                    meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null));
            boolean effectiveFlushBeforeCompact = harness.memoryEnabled() && !vikingMemory
                && harness.compactionFlushBeforeCompact();
            String envSoftCap = System.getenv("AGENT_COMPACTION_SOFT_CAP_TOKENS");
            int softCapTokens = AdaptiveCompactionMiddleware.parseSoftCapTokens(
                envSoftCap != null ? envSoftCap : harness.compactionSoftCapTokens());
            String envSummaryPrompt = System.getenv("AGENT_COMPACTION_SUMMARY_PROMPT");
            String effectiveSummaryPrompt = AdaptiveCompactionMiddleware.resolveSummaryPrompt(
                (envSummaryPrompt != null && !envSummaryPrompt.isBlank())
                    ? envSummaryPrompt : harness.compactionSummaryPrompt());
            var adaptiveCompaction = new AdaptiveCompactionMiddleware(
                compactionModel, sessionUserStore, modelCatalog, softCapTokens,
                effectiveFlushBeforeCompact, harness.compactionOffloadBeforeCompact(),
                effectiveSummaryPrompt);
            var effectiveDeniedTools = new java.util.LinkedHashSet<String>();
            if (oafConfig.deniedTools() != null) {
                for (var tool : oafConfig.deniedTools()) {
                    if (tool != null && !tool.isBlank()) {
                        effectiveDeniedTools.add(tool.trim());
                    }
                }
            }
            if (!harness.webSearchEnabled()) {
                effectiveDeniedTools.add("web_search");
            }
            if (!effectiveDeniedTools.isEmpty()) {
                var deniedToolsMiddleware = new DeniedToolsMiddleware(effectiveDeniedTools);
                builder.middleware(deniedToolsMiddleware);
                if (deniedToolsMiddleware.requiresPromptSanitization()) {
                    builder.middleware(deniedToolsMiddleware.promptSanitizer());
                }
            }
            builder
                .middleware(adaptiveCompaction)
                .middleware(new StageProgressMiddleware(stageProgressConfig == null || stageProgressConfig.enabled()))
                // 会话级工具过滤（本轮 tools 声明，session-tool-list-design §4）：作用域限
                // MCP+自定义，内置恒保留（内置启停走包级 deniedTools/tools.json）。
                // onReasoning 收敛模型侧 schema（主防线），onActing 兜底 DENY 白名单外
                // 业务工具调用；未传 tools 时零开销直通。三分类/名单解析统一走
                // SessionToolScopeService（与 /tools 查询接口同源）
                .middleware(new ToolFilterMiddleware(sessionToolScopeService))
                .middleware(new ConnectorToolFilterMiddleware(mcpToolRegistrar))
                // 远程子 agent 动态 DENY（travel-fulfillment F16/§6.1）：协议任务携带的
                // context.deny_rules 按工具名拦截执行；非协议轮次无该 RuntimeContext 属性，
                // 零开销直通
                .middleware(new io.agentmanager.framework.service.protocol.ProtocolDenyRulesMiddleware());
            if (browserControlService != null) {
                builder.middleware(new io.agentmanager.framework.browser.BrowserControlMiddleware(
                    browserControlService, sessionKeyResolver));
            }
            builder
                // 工具调用观测（指标计数 + 审计单一写点，覆盖全部协议链路）：置于工具过滤链
                // 内侧（ToolFilter/ProtocolDeny 短路不经过本层），只计真实执行的调用；
                // sessionKeyResolver 复用上方同一实例（turn 级 memo 共享）；toolkit 名单经
                // activeToolkit 懒取——build() 内部 toolkit.copy() 后 Harness 才注册内置工具、
                // watchdog 补偿注册也写在 agent.getToolkit()，名单供给必须指向运行期实例
                // （issue #485：绑 build 前实例会让全部内置工具误归 __unknown__），
                // 未注册/幻觉工具名指标归 __unknown__
                .middleware(new ToolCallObservabilityMiddleware(
                    meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null,
                    toolAuditStore,
                    sessionKeyResolver,
                    oafConfig.slug(),
                    () -> activeToolkit.get().getToolNames()))
                // MCP 用户上下文注入（唯一注入点）：把生效 userId 写入 McpMeta，
                // 供 MCP 工具调用走 _meta / userHeaders 双通道（Channel 链路按 session 反查真实 userId）
                .middleware(io.agentmanager.framework.mcp.McpUserContextMiddleware.withResolver(sessionKeyResolver))
                // 远程子 agent 身份规范化（F10，travel-fulfillment §8 lead-4）：Channel 链路
                // ctx.userId 是网关 peer，agent_spawn 组装 RemoteSubmitContext 直取
                // ctx.getUserId()——仅在纯 spawn 轮次的 acting 作用域内经 session_user
                // 反查写回规范 userId、轮次终止即恢复（PR #62 门禁教训：onAgent 全程改写
                // 会破坏 SDK HITL 挂起/恢复的 ctx 键一致性）。只写 userId 不写 sessionId
                // （设计 §5.6）。置于 McpUserContextMiddleware 之后：后者按 peer 直接反查
                // 写入 McpMeta 的生产行为保持不变
                .middleware(new RemoteUserIdMiddleware(sessionKeyResolver))
                // 会话级技能过滤（本轮 skills 声明，session-skill-list-design §4）：按最后一条
                // USER 消息 metadata 的白名单收敛 <available_skills> / load_skill_through_path。
                // 必须排在下方禁用过滤之前——先立白名单（only/none），禁用中间件再以
                // existing.overlay(disable(...)) 从中剔除禁用集；未传 skills 时零开销直通
                .middleware(new TurnSystemPromptMiddleware())
                .middleware(new SkillFilterMiddleware())
                // 技能禁用过滤（SDK per-call SkillFilter overlay）：被禁用的技能不再出现在
                // 模型侧 <available_skills>，也无法经 load_skill_through_path 加载——覆盖
                // L2 包内 + L4 个人（此前禁用只作用于框架自有视图，SDK 技能仓库不认识标记）
                .middleware(new SkillDisabledFilterMiddleware(
                    skillManageService, userSkillService, sessionKeyResolver))
                // agent_spawn 结果抓取（travel-fulfillment §5.5）：RemoteConfirmBridge 在途任务
                // 登记的唯一入口——解析 agent_spawn 结果文本的 task_id 连同入参交桥登记
                // (session → endpoint, taskId)；缺此中间件则快照轮询（F15 唯一确认源）永不生效，
                // 远程确认卡永不落库。复用上方 sessionKeyResolver 实例（turn 级 memo 共享，
                // 与追踪中间件对原始 ctx 的解析结果一致）；抓取/登记全程 fail-soft 不影响父流
                .middleware(new RemoteSpawnCaptureMiddleware(remoteConfirmBridge, sessionKeyResolver))
                // 远程 spawn 强制同步等待（§16 实测发现）：SDK 远程 spawn 恒异步受理，收割
                // 全靠模型自觉不可靠——注入 SDK force_sync 属性让 spawn 阻塞等子任务完成、
                // 结果确定性回流。仅作用于纯 spawn 轮次（混编/ask 轮次跳过），可经
                // AGENT_REMOTE_SPAWN_SYNC_WAIT=false 关闭
                .middleware(new RemoteSpawnForceSyncMiddleware(
                    props.agentProtocol() == null || props.agentProtocol().remoteSpawnSyncWait(),
                    props.agentProtocol() != null ? props.agentProtocol().remoteSpawnSyncWaitSeconds() : 120,
                    remoteSpawnTargetNames(oafConfig)))
                // 单轮停止投递路由（POST /threads/{sid}/stop）：把网关改写后的
                // (agent 实例, userId, sessionId) 登记到 TurnControlRegistry，供属主副本
                // 的 TurnStopWatcher 调用 SDK 按会话 interrupt。order=3（最外层），
                // 保证任何可能短路的中间件之前完成登记
                .middleware(new TurnInterruptMiddleware(turnControlRegistry, sessionKeyResolver, turnStopWatcher))
                // 空完成恢复（思维模型 thinking 耗尽 max_tokens 后只产出 ThinkingBlock 无实际输出时自动重试）
                .hook(new EmptyCompletionRecoveryHook())
                // UI 交互上下文注入（4.7）：PreCall 时按会话 metadata 注入 ui_context（失败不阻断）
                .hook(new UiContextInjectionHook(uiContextStore))
                .workspace(workspacePath)
                .distributedStore(distributedStore);

            // 回合起始用户输入归档（2026-10-12）：SDK 整轮结束才落库 agent_state/session_message，
            // turn 执行中 /history 为空——刷新/进历史会话详情前置归档用户提问，助手回复待
            // turn 结束 write-through 补齐。归档关闭（AGENT_HISTORY_ARCHIVE_ENABLED=false）时不装配。
            if (sessionMessageStore != null
                    && (historyConfig == null || historyConfig.archiveEnabled())) {
                builder.middleware(new io.agentmanager.framework.service.TurnInputArchiveMiddleware(
                    sessionMessageStore));
                // 压缩前上下文增量归档（oa-1110-repro-fixes-design §2.2）：SDK 2.0.3 整轮只在
                // doCall 结束落库，CompactionMiddleware.onReasoning 在 turn 中途就地 clear 上下文
                // ——长 turn 中途触发压缩时，压缩点之前的 tool_use/tool_result 从未进 session_message
                // （「历史执行过程缺失」根因）。order=2 外层于压缩中间件（默认 1），每步推理前
                // 差量幂等归档（session-history-archive-design §12.4 预留后手落地）
                builder.middleware(new io.agentmanager.framework.service.PreCompactionArchiveMiddleware(
                    sessionMessageStore));
            }

            // 远程子 agent 声明（travel-fulfillment B1，§8 lead-1）：OAF agents[].endpoint
            // 非空者注册为 SDK 远程声明（经 Agent Protocol 调度子服务 /tasks）；endpoint
            // 为空者不在此注册，维持 workspace subagents/*.md 本地链路（同一包可混用）。
            // headers 统一来自 AGENT_REMOTE_HEADERS_JSON（服务间认证 token 等，值走 env 不进包）。
            var remoteSubagents = buildRemoteSubagentDeclarations(oafConfig);
            if (!remoteSubagents.isEmpty()) {
                builder.subagents(remoteSubagents);
            } else if (oafConfig.subAgents() == null || oafConfig.subAgents().isEmpty()) {
                builder.disableSubagents().disableDynamicSubagents();
            }

            // OAF 包内技能目录注册为市场层（skill 四层优先级 L2）：
            // HarnessSkillMiddleware 每轮推理重扫目录（mtime+size 短路），PVC 上
            // /config/skills 原位变化无需重启即可在下轮生效（动态加载）。
            // writeable=false 只读分发：skill_manage/skill 目录写回被仓库层拒绝（PVC 只读）。
            boolean loadSkillDenied = effectiveDeniedTools.contains(
                io.agentscope.harness.agent.skill.runtime.SkillLoadTool.TOOL_NAME);
            if (loadSkillDenied) {
                builder.disableDefaultWorkspaceSkills();
                builder.skillFilter(io.agentscope.core.skill.SkillFilter.none());
                log.info("Skill loading disabled because '{}' is in deniedTools",
                    io.agentscope.harness.agent.skill.runtime.SkillLoadTool.TOOL_NAME);
            } else {
                var oafSkillsDir = Path.of(props.configDir()).resolve("skills");
                if (java.nio.file.Files.isDirectory(oafSkillsDir)) {
                    builder.skillRepository(new io.agentscope.core.skill.repository.FileSystemSkillRepository(
                        oafSkillsDir, false, "oaf-package"));
                    log.info("OAF skill repository registered (dynamic L2): {}", oafSkillsDir);
                } else {
                    log.info("OAF skills dir not found, dynamic skill repository skipped: {}", oafSkillsDir);
                }
            }

            // 沙箱模式：OpenSandboxFilesystemSpec（SANDBOX_ENABLED=true 时注入）
            // 默认模式：RemoteFilesystemSpec（共享存储，不提供 Shell）
            if (sandboxSpec != null) {
                builder.filesystem(sandboxSpec);
                // 请求级 userId 注入：框架内部 exec 不带 RuntimeContext（实测），
                // middleware 在调用链上把 userId 注入沙箱供 stop() 回写
                if (sandboxSpec.getUserKeyMiddleware() != null) {
                    builder.middleware(sandboxSpec.getUserKeyMiddleware());
                }
            } else {
                builder.filesystem(new ConfinedRemoteFilesystemSpec()
                    .isolationScope(IsolationScope.USER));
            }

            // HITL 权限上下文（MCP-only，未启用时跳过装配保持零侵入）
            if (permissionContext != null) {
                builder.permissionContext(permissionContext);
            }

            // 记忆装配分支（openviking-memory-integration-design §11.1 矩阵）：
            //   provider=openviking（且配置齐备）→ SDK 文件记忆全关（双关语义同下），换
            //   VikingMemoryClient 链路（首推理注入中间件 + memory_* 工具桥 + 会话归档
            //   装饰器[装配在 distributedStore]）
            //   memory-enabled=true 且 provider=local → SDK 文件记忆现状
            //   memory-enabled=false → 完全关闭（不跳过 .memory(...) 也不算"完全关闭"，
            //   SDK 仍会以内置默认装配记忆钩子/工具，disableMemoryHooks + disableMemoryTools 双关）
            io.agentscope.core.model.Model memoryModelForFlush = null;
            if (harness.memoryEnabled() && !vikingMemory) {
                var memoryModel = new io.agentmanager.framework.service.TracingModelWrapper(loggingModel, "memory");
                memoryModelForFlush = memoryModel;
                builder
                    // 记忆管理（AGENT_MEMORY_* 可调）
                    .memory(MemoryConfig.builder()
                        .flushTrigger(MemoryConfig.FlushTrigger.throttled(
                            Duration.ofMinutes(harness.memoryFlushThrottleMinutes())))
                        .consolidationMaxTokens(harness.memoryConsolidationMaxTokens())
                        .consolidationMinGap(Duration.ofMinutes(harness.memoryConsolidationMinGapMinutes()))
                        .model(memoryModel)            // ← 包装后的 model（flush + consolidation LLM 调用 span）
                        .build());
            } else {
                builder.disableMemoryHooks().disableMemoryTools();
                if (vikingMemory) {
                    builder.middleware(new VikingMemoryInjectionMiddleware(
                        vikingMemoryClient, sessionKeyResolver, vikingConfig));
                    log.info("OpenViking memory supply active (account={}, sessionCommit={}, "
                        + "SDK file memory disabled)", vikingConfig.account(), vikingConfig.sessionCommit());
                } else {
                    log.info("Memory fully disabled (agent.harness.memory-enabled=false)");
                }
            }

            if (sessionContextStore != null) {
                builder.middleware(new SessionContextInjectionMiddleware(sessionContextStore, sessionKeyResolver));
            }

            boolean readFileDenied = oafConfig.deniedTools() != null
                && oafConfig.deniedTools().stream()
                    .anyMatch(t -> t != null && "read_file".equalsIgnoreCase(t.trim()));
            if (!harness.toolEvictionEnabled() || readFileDenied) {
                builder.disableToolResultEviction();
                if (readFileDenied && harness.toolEvictionEnabled()) {
                    log.warn("ToolResultEviction auto-disabled because 'read_file' is in deniedTools");
                }
            } else {
                int maxChars = harness.toolEvictionMaxChars() > 0
                    ? harness.toolEvictionMaxChars() : ToolResultEvictionConfig.DEFAULT_MAX_RESULT_CHARS;
                int previewChars = harness.toolEvictionPreviewChars() > 0
                    ? Math.min(harness.toolEvictionPreviewChars(), maxChars)
                    : ToolResultEvictionConfig.DEFAULT_PREVIEW_CHARS;
                builder.toolResultEviction(ToolResultEvictionConfig.builder()
                    .maxResultChars(maxChars)
                    .previewChars(previewChars)
                    .build());
            }

            if (harness.skillManageEnabled() && !loadSkillDenied) {
                builder.enableSkillManageTool(true);
            }

            if (!effectiveDeniedTools.isEmpty()) {
                var toolsConfig = new io.agentscope.harness.agent.tools.ToolsConfig();
                toolsConfig.setDeny(List.copyOf(effectiveDeniedTools));
                builder.toolsConfig(toolsConfig);
            }

            var agent = builder
                .compaction(CompactionConfig.builder()
                    .triggerMessages(0)
                    .triggerTokens(Integer.MAX_VALUE)
                    .reserved(harness.compactionReservedTokens())
                    .keepMessages(harness.compactionKeepMessages())
                    .flushBeforeCompact(effectiveFlushBeforeCompact)
                    .offloadBeforeCompact(harness.compactionOffloadBeforeCompact())
                    .summaryPrompt(effectiveSummaryPrompt)
                    .model(compactionModel)
                    .build())
                .enablePlanMode(harness.planModeEnabled())
                .build();
            if (effectiveFlushBeforeCompact || harness.compactionOffloadBeforeCompact()) {
                var flushModel = (effectiveFlushBeforeCompact && memoryModelForFlush != null)
                    ? memoryModelForFlush : compactionModel;
                adaptiveCompaction.attachFlushManager(
                    new io.agentscope.harness.agent.memory.MemoryFlushManager(
                        agent.getWorkspaceManager(), flushModel));
            }
            activeToolkit.set(agent.getToolkit());

            // 权限覆盖校验（仅启用权限系统时）：内置白名单 vs 实际注册集，SDK 升级漂移时 ERROR 提示
            if (permissionContext != null) {
                verifyToolCoverage(agent, oafConfig, customToolNames, permCfg.mcpNames());
            }

            log.info("HarnessAgent created: {} (model: {}, workspace: {})",
                oafConfig.name(), llm.modelId(), workspacePath);
            return agent;
        } catch (Exception e) {
            log.error("Failed to create AgentScope agent: {}", e.getMessage(), e);
            throw new RuntimeException("Agent creation failed", e);
        }
    }

    /** ChatModel 装配统一走 {@link io.agentmanager.framework.config.ChatModelFactory}（托管/系统模型共用同一口径）；public 供 config 包单测断言上下文窗口透传 */
    public io.agentscope.extensions.model.openai.OpenAIChatModel buildChatModel(
        AgentManagerProperties.LLMConfig llm,
        AgentManagerProperties.HarnessConfig harness) {
        return io.agentmanager.framework.config.ChatModelFactory.build(llm, harness);
    }

    /** 合成 MCP server 名（OVK_MCP_SHARED_CONTEXT 注入的 server 标识，注入守卫同名判据） */
    static final String SYNTHETIC_OPENVIKING_SERVER = "openviking";

    /**
     * 合成 openviking server 声明的唯一构造点：configDir 与声明式 server 同布局
     * （mcp-configs/{server}，backend agentgen.go 同款），权限装载经
     * McpToolRegistrar.resolveMcpDir 落包内 {@code mcp-configs/openviking/config.yaml}
     * （issue #479：修复前 configDir="" 回退查 {包根}/openviking，文档位置声明被静默忽略）。
     */
    static OafConfig.McpServerConfig syntheticOpenvikingServerConfig() {
        return new io.agentmanager.framework.model.OafConfig.McpServerConfig(
            SYNTHETIC_OPENVIKING_SERVER, SYNTHETIC_OPENVIKING_SERVER, "1.0.0",
            "mcp-configs/" + SYNTHETIC_OPENVIKING_SERVER, false);
    }

    /**
     * 合成 MCP server openviking 注入（OVK_MCP_SHARED_CONTEXT，openviking-memory-integration-design
     * §11.1）：服务身份 ADMIN key 固定 Bearer 连接 {@code {url}/mcp}（streamable HTTP），
     * 暴露 account 级共享工具（find/search/read/rule_search/add_resource 等，见 OpenViking
     * MCP 工具表）；per-user 记忆不走 MCP（共享连接无法 per-user 换身份，设计 §7）。
     * 工具权限唯一来源 = 包内 {@code mcp-configs/openviking/config.yaml} 的
     * permissions.tools（permissions-only，与全部 MCP server 同源）。连接失败 fail-soft
     * 仅告警（对齐 registerOne 语义），不影响 agent 构建；句柄进共享缓存，断联由
     * McpConnectionWatchdog 换芯/补偿自愈（issue #415）。
     *
     * <p>frontmatter 已声明同名 MCP server 守卫（评审 P3）：包 frontmatter mcpServers
     * 显式声明 openviking 时（用户自带 OpenViking 直连声明）合成注入跳过——declared
     * 声明优先，杜绝同名双注入与权限来源含混。上一代合成注入的残留注册表项不在此
     * 清理（注入点无法区分「本代首次构建」与「回滚窗口内的重复构建」）：由 reloadAgent
     * 代际收口移除（{@code McpToolRegistrar.removeSyntheticServers}，swap 成功后调用），
     * 构建期则由 collectPermissionRules 跳过 declared 同名兜底——串台/双探测/规则覆盖
     * 三道防线各守其位。
     */
    private void registerVikingSharedContextMcp(io.agentscope.core.tool.Toolkit toolkit, OafConfig oafConfig) {
        if (oafConfig.mcpServers().stream()
                .anyMatch(m -> SYNTHETIC_OPENVIKING_SERVER.equals(m.server()))) {
            log.warn("[viking] frontmatter already declares MCP server '{}', synthetic shared-context "
                + "injection skipped (declared declaration wins)", SYNTHETIC_OPENVIKING_SERVER);
            return;
        }
        // base 连接工厂（注册与换芯共用同一 factory，单一真相源）：产物 = UserScoped(EMPTY)
        // 装饰的 base（与 declared 路径 buildBaseClient 产物形态对称——_meta reqHeader:* 剥离
        // 卫生常驻，本 server 无 userHeaders 声明即无 header 注入），装饰收在 factory 内，
        // 换芯后形态不漂移（评审 P1）
        java.util.function.Supplier<io.agentscope.core.tool.mcp.McpClientWrapper> baseFactory = () -> {
            var builder = io.agentscope.core.tool.mcp.McpClientBuilder.create(SYNTHETIC_OPENVIKING_SERVER);
            builder.streamableHttpTransport(vikingConfig.url() + "/mcp");
            builder.header("Authorization", "Bearer " + vikingConfig.adminKey());
            var base = builder.buildAsync().block();
            if (base == null) {
                return null;
            }
            return new io.agentmanager.framework.mcp.UserScopedMcpClientWrapper(
                base, io.agentmanager.framework.mcp.UserHeaderRule.EMPTY);
        };
        var synthetic = syntheticOpenvikingServerConfig();
        var registered = mcpToolRegistrar.registerSyntheticClient(toolkit, synthetic, baseFactory);
        log.info("[viking] shared-context MCP server registered: {} (tools={})",
            registered, registered != null ? "account-shared find/search/read/..." : "none");
    }

    /** remoteHeadersJson 解析用（ObjectMapper 线程安全，复用实例） */
    private static final com.fasterxml.jackson.databind.ObjectMapper REMOTE_HEADERS_MAPPER =
        new com.fasterxml.jackson.databind.ObjectMapper();

    /** 远程声明 spawn 目标名集（subAgents() 中 endpoint 非空者）：force-sync 中间件的作用域判据 */
    static java.util.Set<String> remoteSpawnTargetNames(OafConfig oafConfig) {
        var names = new java.util.HashSet<String>();
        for (var sa : oafConfig.subAgents()) {
            if (sa.endpoint() != null && !sa.endpoint().isBlank()) {
                names.add(sa.agent());
            }
        }
        return names;
    }

    /**
     * 构造远程子 agent 声明（travel-fulfillment-agent-protocol-design §8 lead-1，B1 Agent Protocol）：
     * OAF agents[].endpoint 非空者映射为 SDK SubagentDeclaration——name=agent、
     * description=role、url=endpoint、remoteStreaming=true（子事件全文回流父 SSE）、
     * remoteStreamDetail=FULL、remoteAskPolicy=PROPAGATE（M0 F15 实测父流不转发确认
     * 事件，确认以 RemoteConfirmBridge 快照轮询为唯一来源，PROPAGATE 保留为语义声明）。
     * headers 解析自 AgentManagerProperties 的 agentProtocol().remoteHeadersJson
     * （agent.agent-protocol.remote-headers-json ← AGENT_REMOTE_HEADERS_JSON：JSON 对象、
     * 值须为字符串）——解析失败记 warn 跳过而非启动失败（子服务侧 AuthFilter 对
     * 无/错 token 兜底 401）。
     * endpoint 为空者不映射，维持 workspace subagents/*.md 本地链路（可混用）。
     *
     * <p>public：供单测断言声明映射（与 {@link #buildPermissionContext} 同例）。
     */
    public java.util.List<SubagentDeclaration> buildRemoteSubagentDeclarations(OafConfig oafConfig) {
        var declarations = new java.util.ArrayList<SubagentDeclaration>();
        for (var agent : oafConfig.subAgents()) {
            var endpoint = agent.endpoint();
            if (endpoint == null || endpoint.isBlank()) {
                continue; // 本地 subagent：走 WorkspaceInitializer 生成 subagents/*.md
            }
            var declared = SubagentDeclaration.builder()
                .name(agent.agent())
                // SDK build() 校验 description 非空（blank 直接拒绝构建）：role 缺失时回落
                // agent 名兜底，路由语义弱化但不阻断装配（描述质量影响委派路由，设计 §13.6）
                .description(agent.role() != null && !agent.role().isBlank()
                    ? agent.role() : agent.agent())
                .url(endpoint)
                .remoteStreaming(true)
                .remoteStreamDetail(RemoteStreamDetail.FULL)
                .remoteAskPolicy(RemoteAskPolicy.PROPAGATE);
            var headers = parseRemoteHeaders();
            if (!headers.isEmpty()) {
                declared.headers(headers);
            }
            declarations.add(declared.build());
            log.info("Remote subagent declared: {} -> {}", agent.agent(), endpoint);
        }
        return declarations;
    }

    /**
     * 解析 agent.agent-protocol.remote-headers-json（AGENT_REMOTE_HEADERS_JSON）为
     * header 映射：空白/缺失返回空 map；JSON 非法或非对象、值非字符串时记 warn 跳过
     * 对应内容（fail-soft，不阻断 agent 构建）。
     */
    private java.util.Map<String, String> parseRemoteHeaders() {
        var protocol = props.agentProtocol();
        var json = protocol != null ? protocol.remoteHeadersJson() : null;
        if (json == null || json.isBlank()) {
            return java.util.Map.of();
        }
        com.fasterxml.jackson.databind.JsonNode node;
        try {
            node = REMOTE_HEADERS_MAPPER.readTree(json);
        } catch (Exception e) {
            log.warn("agent.remote-headers-json parse failed, remote headers skipped: {}", e.getMessage());
            return java.util.Map.of();
        }
        if (node == null || !node.isObject()) {
            log.warn("agent.remote-headers-json is not a JSON object, remote headers skipped");
            return java.util.Map.of();
        }
        var headers = new java.util.LinkedHashMap<String, String>();
        node.fields().forEachRemaining(entry -> {
            var value = entry.getValue();
            if (value == null || value.isNull()) {
                log.warn("agent.remote-headers-json entry '{}' is null, skipped", entry.getKey());
                return;
            }
            if (!value.isTextual()) {
                log.warn("agent.remote-headers-json entry '{}' is not a string, skipped", entry.getKey());
                return;
            }
            headers.put(entry.getKey(), value.asText());
        });
        return headers;
    }

    /**
     * 装配 HITL 权限上下文（MCP + 自定义/内置工具，见 docs/hitl-permission-plan.md 6.1）：
     * 1. 仅当存在 MCP tools 显式规则、require_confirmation=true 或 frontmatter
     *    config.permission.tools 声明时启用（未配置返回 null，零侵入）
     * 2. 自定义/内置工具：frontmatter 显式声明走对应 allow/ask/deny 规则；
     *    未声明默认 ALLOW（覆盖 DEFAULT mode 兜底 ASK，保持既有行为）
     * 3. MCP 工具：显式规则 + 未声明兜底（require_confirmation → ask，否则 allow）；
     *    与 MCP 裸名冲突时以 MCP 规则为准
     *
     * 规则匹配为精确工具名映射（PermissionEngine.rulesFor = map.get(name)，无通配符）。
     * 内置工具名单无法在 build 前运行时枚举（内置工具注册发生在 Builder.build() 内部），
     * 使用 BUILT_IN_TOOL_NAMES 静态白名单（javap 从 jar 提取验证）+ verifyToolCoverage 构建后校验。
     *
     * <p>public：供 config 包的单测（AgentScopeConfigTest）断言规则装配结果。
     */
    public io.agentscope.core.permission.PermissionContextState buildPermissionContext(
            OafConfig oafConfig,
            McpToolRegistrar.PermissionRuleResult permCfg,
            Set<String> customToolNames) {
        var requireAll = oafConfig.runtimeConfig().requireConfirmation();
        var customRules = oafConfig.runtimeConfig().permissionTools();
        var hasCustomRules = customRules != null && !customRules.isEmpty();
        if (permCfg.tools().isEmpty() && !requireAll && !hasCustomRules) {
            return null;
        }

        var pb = io.agentscope.core.permission.PermissionContextState.builder()
            .mode(permCfg.mode());

        // ① 自带工具（内置白名单 + 本次注册的自定义 @Tool）：显式声明优先，未声明自动放行
        var builtinNames = new HashSet<String>();
        builtinNames.addAll(BUILT_IN_TOOL_NAMES);
        builtinNames.addAll(customToolNames);
        for (var toolName : builtinNames) {
            if (permCfg.mcpNames().contains(toolName)) {
                continue; // 与 MCP 重名时以 MCP 规则为准
            }
            var declared = hasCustomRules ? customRules.get(toolName) : null;
            if (declared == null) {
                pb.addAllowRule(toolName,
                    new io.agentscope.core.permission.PermissionRule(
                        toolName, null,
                        io.agentscope.core.permission.PermissionBehavior.ALLOW, "builtinAutoAllow"));
                continue;
            }
            var rule = new io.agentscope.core.permission.PermissionRule(
                toolName, null,
                io.agentscope.core.permission.PermissionBehavior.valueOf(declared.toUpperCase()),
                "frontmatter");
            switch (declared) {
                case "allow" -> pb.addAllowRule(toolName, rule);
                case "ask" -> pb.addAskRule(toolName, rule);
                case "deny" -> pb.addDenyRule(toolName, rule);
            }
        }

        // ② MCP 工具：显式规则 + 兜底（未声明：require_confirmation=true → ask，否则 allow）
        for (var name : permCfg.mcpNames()) {
            var behavior = permCfg.tools().getOrDefault(name, requireAll ? "ask" : "allow");
            var rule = new io.agentscope.core.permission.PermissionRule(
                name, null,
                io.agentscope.core.permission.PermissionBehavior.valueOf(behavior.toUpperCase()),
                "projectSettings");
            switch (behavior) {
                case "allow" -> pb.addAllowRule(name, rule);
                case "ask" -> pb.addAskRule(name, rule);
                case "deny" -> pb.addDenyRule(name, rule);
            }
        }

        // ③ 声明了未注册工具（deniedTools 排除/名字写错）→ 告警忽略，规则不生效；
        //    声明的是 MCP 注册名（mcp__{server}__{tool}，含合成 server）→ 同样不生效并告警：
        //    frontmatter config.permission.tools 不承载 MCP 工具（OafConfig.RuntimeConfig
        //    契约），MCP 规则唯一来源是 mcp-configs/{server}/config.yaml permissions.tools
        //    （issue #415：此前该情况静默 continue，ask/deny 声明看似生效实被丢弃）
        if (hasCustomRules) {
            var known = new HashSet<String>();
            known.addAll(builtinNames);
            known.addAll(permCfg.mcpNames());
            for (var name : customRules.keySet()) {
                if (permCfg.mcpNames().contains(name)) {
                    log.warn("config.permission.tools declares '{}' but MCP tool rules come from "
                        + "mcp-configs/{{server}}/config.yaml permissions.tools; frontmatter declaration ignored",
                        name);
                } else if (!known.contains(name)) {
                    log.warn("config.permission.tools declares '{}' but no such tool is registered "
                        + "(deniedTools filtered or typo), rule ignored", name);
                }
            }
        }

        log.info("Permission system enabled (MCP + custom): mode={}, mcpRules={}, customRules={}",
            permCfg.mode(), permCfg.tools().size(), hasCustomRules ? customRules.size() : 0);
        return pb.build();
    }

    /** 反射提取 @Tool 注册名集合（注解无 name 时取方法名，与 Toolkit.registerTool 派生规则一致） */
    private static Set<String> toolToolNames(Object tool) {
        var names = new LinkedHashSet<String>();
        for (var method : tool.getClass().getMethods()) {
            var ann = method.getAnnotation(io.agentscope.core.tool.Tool.class);
            if (ann != null) {
                names.add(ann.name().isBlank() ? method.getName() : ann.name());
            }
        }
        return names;
    }

    /**
     * 构建后校验权限覆盖：实际注册工具集 vs 白名单（内置 + 自定义 + MCP）。
     * 未覆盖工具在 DEFAULT mode 下会触发 ASK（自带工具应放行）——SDK 升级、
     * builder 开关变化导致内置名漂移时打 ERROR 日志提示更新 BUILT_IN_TOOL_NAMES。
     * deniedTools 由 Harness tools.json 侧隐藏，不计入风险。
     */
    private void verifyToolCoverage(HarnessAgent agent, OafConfig oafConfig,
                                    Set<String> customToolNames, Set<String> mcpNames) {
        var covered = new HashSet<String>();
        covered.addAll(BUILT_IN_TOOL_NAMES);
        covered.addAll(customToolNames);
        covered.addAll(mcpNames);

        var actual = new TreeSet<>(agent.getToolkit().getToolNames());
        var uncovered = new TreeSet<>(actual);
        uncovered.removeAll(covered);
        if (oafConfig.deniedTools() != null) {
            uncovered.removeAll(oafConfig.deniedTools());
        }
        if (!uncovered.isEmpty()) {
            log.error("Permission coverage gap: tools {} are NOT covered by ALLOW/ASK/DENY rules "
                    + "and will trigger ASK in DEFAULT mode. Harness built-in tool names changed after "
                    + "SDK upgrade? Update HarnessAgentFactory.BUILT_IN_TOOL_NAMES or declare "
                    + "permissions.tools in mcp-configs/{server}/config.yaml. Actual tools: {}",
                uncovered, actual);
        } else {
            log.info("Permission coverage verified: {} actual tools, {} with rules",
                actual.size(), covered.size());
        }
    }

    /**
     * system prompt 去重（first-llm-latency 缺口②）：SDK {@code WorkspaceContextMiddleware} 会把
     * workspace 的 AGENTS.md（由 {@link WorkspaceInitializer} 自 OAF frontmatter+body 生成）注入
     * {@code <loaded_context>}——sysPrompt 再带全文则正文进两遍（实测 -832 字符 / -4.5% input tokens）。
     * 仅当 workspace/AGENTS.md <b>存在</b>时只保留首行标题（标题保留 name 语境）；AGENTS.md 缺失
     * （workspace 未初始化/历史布局）或正文只有一行时原样返回，防 persona 丢失。
     */
    String deduplicatedSysPrompt(io.agentmanager.framework.model.OafConfig oafConfig) {
        var prompt = oafConfig.systemPrompt();
        if (prompt == null || prompt.isBlank() || !prompt.contains("\n")) {
            return prompt;
        }
        try {
            var agentsMd = java.nio.file.Path.of(props.resolvedWorkspaceBaseDir())
                .resolve(".agentscope").resolve("workspace").resolve("AGENTS.md");
            if (!java.nio.file.Files.isRegularFile(agentsMd)) {
                return prompt;
            }
            var firstLine = prompt.substring(0, prompt.indexOf('\n')).stripTrailing();
            log.debug("sysPrompt deduplicated (AGENTS.md injected via loaded_context): {} -> {} chars",
                prompt.length(), firstLine.length());
            return firstLine;
        } catch (Exception e) {
            // 判定失败按未去重处理（多余正文只多花 token，不改变语义）
            return prompt;
        }
    }
}
