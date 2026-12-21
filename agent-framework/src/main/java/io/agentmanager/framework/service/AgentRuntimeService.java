package io.agentmanager.framework.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.mcp.ChatRequestHeaders;
import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentmanager.framework.model.OafConfig;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

public class AgentRuntimeService {
    private static final Logger log = LoggerFactory.getLogger(AgentRuntimeService.class);

    private final OafConfig oafConfig;
    private final String tenantPrefix;
    private final ConfirmContextStore confirmContextStore;
    /**
     * AgentState 读取器：HITL 恢复时从 state 重建 ASKING 的 ToolUseBlock。
     * 可为 null（部分测试按 5 参构造），此时回落 confirm_context 表。
     */
    private AgentStateReader agentStateReader;

    private volatile io.agentscope.harness.agent.HarnessAgent agent;
    private final List<Map<String, Object>> mcpConfigs;

    /**
     * per-session agent 隔离（上游 #2849 的 app 级 workaround，SANDBOX_SESSION_AGENT_ISOLATION 开关）：
     * 并行 turn 互踩 harness 单槽 {@code SandboxBackedFilesystem}（B 的 releaseForCall 清空/覆盖
     * 共享指针 → A 的活跃长任务抛 "No active sandbox"）。开启后每会话独占 agent 实例，单例不再被
     * 跨会话并发读写。实例由 {@link #sessionAgentFactory} 惰性构建，正确性状态全在共享存储
     * （checkpoint/turn_lease/confirm_context），驱逐/重建不破坏语义——同会话互斥由 turn_lease 裁决。
     */
    private final SessionAgentCache sessionAgents;
    /** 会话级 agent 构建工厂：null = 隔离关闭，全部走共享单例 {@link #agent} */
    private volatile java.util.function.Supplier<io.agentscope.harness.agent.HarnessAgent> sessionAgentFactory;

    public AgentRuntimeService(
        OafConfig oafConfig,
        io.agentscope.harness.agent.HarnessAgent agent,
        List<Map<String, Object>> mcpConfigs,
        ConfirmContextStore confirmContextStore
    ) {
        this(oafConfig, agent, mcpConfigs, confirmContextStore, false, 0, 0);
    }

    /** 隔离开启时的完整构造：cacheMax=0 取默认 500，cacheTtlMinutes=0 取默认 30 */
    public AgentRuntimeService(
        OafConfig oafConfig,
        io.agentscope.harness.agent.HarnessAgent agent,
        List<Map<String, Object>> mcpConfigs,
        ConfirmContextStore confirmContextStore,
        boolean sessionIsolationEnabled,
        int cacheMax,
        int cacheTtlMinutes
    ) {
        this.oafConfig = oafConfig;
        this.tenantPrefix = oafConfig.slug();
        this.agent = agent;
        this.mcpConfigs = mcpConfigs;
        this.confirmContextStore = confirmContextStore;
        this.sessionAgents = sessionIsolationEnabled
            ? new SessionAgentCache(cacheMax > 0 ? cacheMax : 500,
                cacheTtlMinutes > 0 ? cacheTtlMinutes : 30)
            : null;
    }

    private volatile SessionUserStore sessionUserStore;
    private volatile ModelCatalog modelCatalog;

    /** 注入 AgentState 读取器（Bean 装配时调用；测试可不注入，回落 confirm_context） */
    public void setAgentStateReader(AgentStateReader agentStateReader) {
        this.agentStateReader = agentStateReader;
    }

    public void setSessionModelResolver(SessionUserStore sessionUserStore, ModelCatalog modelCatalog) {
        this.sessionUserStore = sessionUserStore;
        this.modelCatalog = modelCatalog;
    }

    private io.agentscope.core.model.Model resolveActiveModel(RuntimeContext ctx) {
        return SessionModelMiddleware.resolveEffectiveModel(sessionUserStore, modelCatalog, ctx);
    }

    /** per-session 隔离是否生效（观测/日志判断用） */
    public boolean sessionIsolationEnabled() {
        return sessionAgents != null;
    }

    /**
     * 注册会话级 agent 构建工厂（装配期调用，reload 时由 OafReloadService 更新为新构建器）。
     * 工厂内应完成全新的 Toolkit/MCP/sandbox spec 组装——与本类持有的共享 agent 等价但独立。
     */
    public void setSessionAgentFactory(
            java.util.function.Supplier<io.agentscope.harness.agent.HarnessAgent> factory) {
        this.sessionAgentFactory = factory;
    }

    public String tenantPrefix() { return tenantPrefix; }
    public String name() { return oafConfig.name(); }
    public String description() { return oafConfig.description(); }
    public OafConfig oafConfig() { return oafConfig; }

    public String buildSystemPrompt() {
        var sb = new StringBuilder(oafConfig.systemPrompt());
        if (!mcpConfigs.isEmpty()) {
            sb.append("\n\n## Available MCP Servers\n");
            for (var mc : mcpConfigs) {
                @SuppressWarnings("unchecked")
                var tools = (Map<String, Object>) mc.getOrDefault("tools", Map.of());
                @SuppressWarnings("unchecked")
                var selected = (List<Map<String, Object>>) tools.getOrDefault("selectedTools", List.of());
                var toolNames = selected.stream()
                    .filter(t -> (boolean) t.getOrDefault("enabled", true))
                    .map(t -> (String) t.get("name"))
                    .toList();
                sb.append("- **").append(mc.getOrDefault("server", "unknown")).append("** (")
                  .append(toolNames.size()).append(" tools: ")
                  .append(String.join(", ", toolNames.subList(0, Math.min(10, toolNames.size()))))
                  .append(")\n");
            }
        }
        return sb.toString();
    }

    public List<String> toolsList() {
        return oafConfig.tools();
    }

    private String makeThreadId(String threadId) {
        // AgentStateStore ID 不允许包含路径分隔符，替换 slug 中的 "/"
        // Windows 不允许冒号出现在路径段中，用 "__" 替代 ":" 作为分隔符
        return tenantPrefix.replace("/", "-") + "__" + threadId;
    }

    private String resolveUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            return oafConfig.vendorKey();
        }
        return userId;
    }

    public Map<String, Object> invoke(String message, String threadId) {
        return invoke(message, threadId, oafConfig.vendorKey());
    }

    /**
     * 同步调用，支持多租户：userId 由调用方显式传递。
     */
    public Map<String, Object> invoke(String message, String threadId, String userId) {
        if (threadId == null || threadId.isEmpty()) {
            threadId = UUID.randomUUID().toString();
        }
        var fullThreadId = makeThreadId(threadId);
        var resolvedUserId = io.agentmanager.framework.util.PathSafe.sanitize(resolveUserId(userId));

        log.info("[invoke] start: threadId={}, userId={}, messageLen={}", fullThreadId, resolvedUserId, message.length());
        try {
            var ctx = RuntimeContext.builder()
                .sessionId(fullThreadId)
                .userId(resolvedUserId)
                .build();

            var userMsg = new UserMessage("user", message);
            var result = getAgent(fullThreadId).call(List.of(userMsg), ctx).block();

            var responseText = result != null ? result.getTextContent() : "";
            log.info("[invoke] done: threadId={}, responseLen={}", fullThreadId, responseText.length());
            return Map.of("response", responseText, "thread_id", threadId);
        } catch (Exception e) {
            log.error("[invoke] failed: threadId={}, userId={}, error={}", fullThreadId, resolvedUserId, e.getMessage(), e);
            return Map.of("response", "[Agent:" + name() + "] Error: " + e.getMessage(), "thread_id", threadId);
        }
    }

    public Flux<Map<String, Object>> invokeStream(String message, String threadId) {
        return invokeStream(message, threadId, oafConfig.vendorKey());
    }

    /**
     * 流式调用，支持多租户：userId 由调用方显式传递。
     */
    public Flux<Map<String, Object>> invokeStream(String message, String threadId, String userId) {
        var tid = threadId != null && !threadId.isEmpty() ? threadId : UUID.randomUUID().toString();
        var fullThreadId = makeThreadId(tid);
        var resolvedUserId = io.agentmanager.framework.util.PathSafe.sanitize(resolveUserId(userId));
        var ctx = RuntimeContext.builder()
            .sessionId(fullThreadId)
            .userId(resolvedUserId)
            .build();

        log.info("[invokeStream] start: threadId={}, userId={}, messageLen={}", fullThreadId, resolvedUserId, message.length());

        var userMsg = new UserMessage("user", message);

        return Flux.create(sink -> {
            sink.next(Map.of("type", "task_update", "id", tid, "state", "working"));

            var upstream = getAgent(fullThreadId).streamEvents(List.of(userMsg), ctx)
                .doOnNext(event -> forwardEvent(sink, event, tid, fullThreadId, null, null, null))
                .doOnError(e -> {
                    log.error("[invokeStream] stream error: threadId={}, error={}", fullThreadId, e.getMessage(), e);
                    sink.next(Map.of("type", "error", "task_id", tid, "error", e.getMessage()));
                    sink.next(Map.of("type", "done"));
                    sink.complete();
                })
                .doOnComplete(() -> {
                    log.info("[invokeStream] done: threadId={}", fullThreadId);
                    if (!sink.isCancelled()) {
                        sink.complete();
                    }
                })
                .subscribe();
            sink.onDispose(upstream);
        });
    }

    public void setAgent(io.agentscope.harness.agent.HarnessAgent agent) {
        this.agent = agent;
    }

    /** 当前 agent（volatile，reload 切换后立即可见）。 */
    public io.agentscope.harness.agent.HarnessAgent getAgent() {
        return this.agent;
    }

    /**
     * 会话级 agent：隔离开启时按 sessionId 取/建（LRU+TTL 驱逐），未开启或 sid 缺失时
     * 回退共享单例——调用方语义与 {@link #getAgent()} 完全一致，可无脑替换。
     */
    public io.agentscope.harness.agent.HarnessAgent getAgent(String sessionId) {
        if (sessionAgents == null || sessionId == null || sessionId.isBlank()) {
            return this.agent;
        }
        return sessionAgents.get(sessionId);
    }

    /** 驱逐某会话的隔离实例（HITL 挂起等需要确定性重建的场景预留；当前无调用方） */
    public void evictSessionAgent(String sessionId) {
        if (sessionAgents != null && sessionId != null) {
            sessionAgents.remove(sessionId);
        }
    }

    /** 清空全部会话级实例（OAF reload 世代失效：旧实例按旧配置构建，一律作废重建） */
    public void evictAllSessionAgents() {
        if (sessionAgents != null) {
            int n = sessionAgents.size();
            sessionAgents.clear();
            if (n > 0) {
                log.info("[session-agent] generation invalidated: {} per-session instance(s) evicted", n);
            }
        }
    }

    /** 当前会话级实例数（观测/单测用；隔离关闭恒为 0） */
    public int sessionCacheSize() {
        return sessionAgents != null ? sessionAgents.size() : 0;
    }

    /**
     * OAF reload 原子切换：替换 agent 引用并返回旧实例（调用方负责旧 agent 的 MCP 收尾）。
     * 下一轮对话生效；进行中 turn 已捕获旧引用，继续在旧 agent 上完成。
     */
    public io.agentscope.harness.agent.HarnessAgent swapAgent(io.agentscope.harness.agent.HarnessAgent next) {
        var old = this.agent;
        this.agent = next;
        return old;
    }

    /**
     * 会话级 agent 缓存：accessOrder LRU + 惰性 TTL 过期（JDK 自带，不引缓存依赖）。
     * computeIfAbsent 保证同会话并发首请求只构建一次；构建失败不缓存（下次重试）。
     * 重建成本被逐会话摊销：MCP 连接经 {@code McpToolRegistrar} 的 per-server 复用层共享，
     * 唯独 SandboxBackedFilesystem/middleware 状态天然 per-instance（这正是隔离的目的）。
     */
    private final class SessionAgentCache {
        private final int max;
        private final long ttlMs;
        private final Object lock = new Object();
        // accessOrder=true：get/put 都把条目移到尾部，eldest=头部即 LRU 淘汰点
        private LinkedHashMap<String, Entry> map;

        SessionAgentCache(int max, int ttlMinutes) {
            this.max = max;
            this.ttlMs = ttlMinutes * 60_000L;
            this.map = new LinkedHashMap<>(64, 0.75f, true);
        }

        io.agentscope.harness.agent.HarnessAgent get(String sid) {
            var factory = sessionAgentFactory;
            if (factory == null) {
                return agent;
            }
            long now = System.currentTimeMillis();
            synchronized (lock) {
                var e = map.get(sid);
                if (e != null && now - e.at < ttlMs) {
                    return e.agent;
                }
                // 过期/不存在：先移除旧条目（构建失败不留脏数据）
                if (e != null) {
                    map.remove(sid);
                }
                io.agentscope.harness.agent.HarnessAgent built;
                try {
                    built = factory.get();
                } catch (RuntimeException ex) {
                    log.error("[session-agent] build failed for sid={}, falling back to shared agent: {}",
                        sid, ex.getMessage(), ex);
                    return agent;
                }
                map.put(sid, new Entry(built, now));
                // LRU 驱逐：仅驱逐无进行中 turn 的实例无法廉价探测，依赖 turn_lease 的
                // 请求互斥——被驱逐实例上的进行中 turn 持有旧引用照常完成（与 reload 同语义）
                while (map.size() > max) {
                    var eldest = map.entrySet().iterator().next();
                    log.info("[session-agent] evict LRU sid={}", eldest.getKey());
                    map.remove(eldest.getKey());
                }
                return built;
            }
        }

        void remove(String sid) {
            synchronized (lock) {
                map.remove(sid);
            }
        }

        /** 世代失效（reload）：清空并替换新 map，避免遍历旧 map 时与新请求竞争 */
        void clear() {
            synchronized (lock) {
                map = new LinkedHashMap<>(64, 0.75f, true);
            }
        }

        int size() {
            synchronized (lock) {
                return map.size();
            }
        }
    }

    private record Entry(io.agentscope.harness.agent.HarnessAgent agent, long at) {}

    /**
     * 逐事件转发（invokeStream 与 resumeWithConfirmStream 共用）：
     * AgentScope 事件 → 前端 SSE 词表（含 AGENT_END → task_update completed + done）。
     * HITL：RequireUserConfirmEvent → permission_ask，并缓存 ToolUseBlock 供确认端点恢复（6.2.1）。
     *
     * @param turnSkills 本轮技能白名单（恢复段继承原轮名单，issue #264）；null=未声明
     */
    private void forwardEvent(FluxSink<Map<String, Object>> sink, AgentEvent event, String tid,
                              String fullThreadId, List<String> turnSkills, String turnSystemPrompt,
                              List<ConnectorSpec> turnConnectors) {
        var type = event.getType();

        // ===== 生命周期事件 =====
        if (type == AgentEventType.AGENT_START) {
            var e = (io.agentscope.core.event.AgentStartEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "agent_start");
            m.put("task_id", tid);
            putIfNotNull(m, "reply_id", e.getReplyId());
            putIfNotNull(m, "session_id", e.getSessionId());
            putIfNotNull(m, "name", e.getName());
            putIfNotNull(m, "role", e.getRole());
            sink.next(m);
        }

        // ===== 文本流式事件 =====
        else if (type == AgentEventType.TEXT_BLOCK_START) {
            var e = (io.agentscope.core.event.TextBlockStartEvent) event;
            sink.next(blockEvent("text_block_start", tid, e.getReplyId(), e.getBlockId()));
        }
        else if (type == AgentEventType.TEXT_BLOCK_DELTA) {
            var e = (io.agentscope.core.event.TextBlockDeltaEvent) event;
            sink.next(Map.of("type", "token", "token", e.getDelta(), "task_id", tid));
        }
        else if (type == AgentEventType.TEXT_BLOCK_END) {
            var e = (io.agentscope.core.event.TextBlockEndEvent) event;
            sink.next(blockEvent("text_block_end", tid, e.getReplyId(), e.getBlockId()));
        }

        // ===== 思维链事件 =====
        else if (type == AgentEventType.THINKING_BLOCK_START) {
            var e = (io.agentscope.core.event.ThinkingBlockStartEvent) event;
            sink.next(blockEvent("thinking_block_start", tid, e.getReplyId(), e.getBlockId()));
        }
        else if (type == AgentEventType.THINKING_BLOCK_DELTA) {
            var e = (io.agentscope.core.event.ThinkingBlockDeltaEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "thinking_block_delta");
            m.put("task_id", tid);
            putIfNotNull(m, "delta", e.getDelta());
            putIfNotNull(m, "reply_id", e.getReplyId());
            putIfNotNull(m, "block_id", e.getBlockId());
            sink.next(m);
        }
        else if (type == AgentEventType.THINKING_BLOCK_END) {
            var e = (io.agentscope.core.event.ThinkingBlockEndEvent) event;
            sink.next(blockEvent("thinking_block_end", tid, e.getReplyId(), e.getBlockId()));
        }

        // ===== 多模态数据事件 =====
        else if (type == AgentEventType.DATA_BLOCK_START) {
            var e = (io.agentscope.core.event.DataBlockStartEvent) event;
            sink.next(blockEvent("data_block_start", tid, e.getReplyId(), e.getBlockId()));
        }
        else if (type == AgentEventType.DATA_BLOCK_DELTA) {
            var e = (io.agentscope.core.event.DataBlockDeltaEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "data_block_delta");
            m.put("task_id", tid);
            putIfNotNull(m, "delta", e.getDelta());
            putIfNotNull(m, "reply_id", e.getReplyId());
            putIfNotNull(m, "block_id", e.getBlockId());
            sink.next(m);
        }
        else if (type == AgentEventType.DATA_BLOCK_END) {
            var e = (io.agentscope.core.event.DataBlockEndEvent) event;
            sink.next(blockEvent("data_block_end", tid, e.getReplyId(), e.getBlockId()));
        }

        // ===== 工具调用流式事件 =====
        else if (type == AgentEventType.TOOL_CALL_START) {
            var tc = (io.agentscope.core.event.ToolCallStartEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_call");
            m.put("task_id", tid);
            putIfNotNull(m, "name", tc.getToolCallName());
            putIfNotNull(m, "tool_call_id", tc.getToolCallId());
            putIfNotNull(m, "reply_id", tc.getReplyId());
            sink.next(m);
        }
        else if (type == AgentEventType.TOOL_CALL_DELTA) {
            var e = (io.agentscope.core.event.ToolCallDeltaEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_call_delta");
            m.put("task_id", tid);
            putIfNotNull(m, "delta", e.getDelta());
            putIfNotNull(m, "tool_call_id", e.getToolCallId());
            putIfNotNull(m, "tool_call_name", e.getToolCallName());
            sink.next(m);
        }
        else if (type == AgentEventType.TOOL_CALL_END) {
            var e = (io.agentscope.core.event.ToolCallEndEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_call_end");
            m.put("task_id", tid);
            putIfNotNull(m, "tool_call_id", e.getToolCallId());
            putIfNotNull(m, "tool_call_name", e.getToolCallName());
            sink.next(m);
        }

        // ===== 工具结果流式事件 =====
        else if (type == AgentEventType.TOOL_RESULT_START) {
            var e = (io.agentscope.core.event.ToolResultStartEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_result_start");
            m.put("task_id", tid);
            putIfNotNull(m, "tool_call_id", e.getToolCallId());
            putIfNotNull(m, "tool_call_name", e.getToolCallName());
            sink.next(m);
        }
        else if (type == AgentEventType.TOOL_RESULT_TEXT_DELTA) {
            var e = (io.agentscope.core.event.ToolResultTextDeltaEvent) event;
            log.info("[DEBUG-RESUME] TOOL_RESULT_TEXT_DELTA tool={} delta={}",
                e.getToolCallName(), String.valueOf(e.getDelta()).length() > 200
                    ? String.valueOf(e.getDelta()).substring(0, 200) : e.getDelta());
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_result_text_delta");
            m.put("task_id", tid);
            putIfNotNull(m, "delta", e.getDelta());
            putIfNotNull(m, "tool_call_id", e.getToolCallId());
            putIfNotNull(m, "tool_call_name", e.getToolCallName());
            sink.next(m);
        }
        else if (type == AgentEventType.TOOL_RESULT_DATA_DELTA) {
            var e = (io.agentscope.core.event.ToolResultDataDeltaEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_result_data_delta");
            m.put("task_id", tid);
            putIfNotNull(m, "tool_call_id", e.getToolCallId());
            putIfNotNull(m, "tool_call_name", e.getToolCallName());
            // DataBlock（SDK 原生二进制）与 ImageBlock（MCP ImageContent 转换产物，issue #492）
            // 统一经 ToolResultMedia 提取，与 AgentEventSseSerializer 词表对齐（snake_case）
            var media = ToolResultMedia.extract(e.getData());
            putIfNotNull(m, "media_type", media.mediaType());
            putIfNotNull(m, "data", media.data());
            putIfNotNull(m, "url", media.url());
            sink.next(m);
        }
        else if (type == AgentEventType.TOOL_RESULT_END) {
            var tr = (io.agentscope.core.event.ToolResultEndEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "tool_result");
            m.put("task_id", tid);
            m.put("state", tr.getState().name());
            putIfNotNull(m, "tool_call_id", tr.getToolCallId());
            putIfNotNull(m, "tool_call_name", tr.getToolCallName());
            sink.next(m);
        }

        // ===== HITL 权限确认事件（6.2.1）=====
        else if (type == AgentEventType.REQUIRE_USER_CONFIRM) {
            var e = (RequireUserConfirmEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "permission_ask");
            m.put("task_id", tid);
            var calls = e.getToolCalls().stream().map(tc -> {
                var c = new LinkedHashMap<String, Object>();
                c.put("tool_call_id", tc.getId());          // ✅ javap 确认：getId() 返回 String
                c.put("name", tc.getName());
                c.put("input", tc.getInput());
                // ToolUseBlock 无 getSuggestedRules()（javap 验证），建议规则在 PermissionDecision 上（P2）
                return c;
            }).toList();
            m.put("tool_calls", calls);
            putIfNotNull(m, "reply_id", e.getReplyId());    // ✅ javap 确认：getReplyId() 返回 String
            // 缓存 ToolUseBlock 供确认端点回填 ConfirmResult（6.3.1；不 complete，agent 暂停等待恢复）
            putConfirmContext(fullThreadId, e, null, null, turnSkills, turnSystemPrompt, null, turnConnectors);
            sink.next(m);
        }

        // ===== 模型调用事件 =====
        else if (type == AgentEventType.MODEL_CALL_START) {
            var e = (io.agentscope.core.event.ModelCallStartEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "model_call_start");
            m.put("task_id", tid);
            putIfNotNull(m, "reply_id", e.getReplyId());
            sink.next(m);
        }
        else if (type == AgentEventType.MODEL_CALL_END) {
            var e = (io.agentscope.core.event.ModelCallEndEvent) event;
            var m = new LinkedHashMap<String, Object>();
            m.put("type", "model_call_end");
            m.put("task_id", tid);
            if (e.getUsage() != null) {
                m.put("input_tokens", e.getUsage().getInputTokens());
                m.put("output_tokens", e.getUsage().getOutputTokens());
                m.put("total_tokens", e.getUsage().getTotalTokens());
            }
            sink.next(m);
        }

        else if (type == AgentEventType.AGENT_RESULT) {
            var e = (io.agentscope.core.event.AgentResultEvent) event;
            var structuredData = io.agentmanager.framework.controller.StructuredEventBridge.extractStructuredData(e.getResult());
            if (structuredData != null) {
                var m = new LinkedHashMap<String, Object>();
                m.put("type", "structured_output");
                m.put("task_id", tid);
                m.put("data", structuredData);
                sink.next(m);
            }
        }

        // ===== 结束事件 =====
        else if (type == AgentEventType.AGENT_END) {
            // 仅 lead 自身的 AGENT_END 终结流：远程子 agent 转发的 AGENT_END（source 非空）
            // 出现在 spawn 调用进行中，提前 done/complete 会截断父流（同 ChatStreamController
            // 收尾 guard，判据收口在 AgentEventSseSerializer#isRemoteForwarded）
            if (io.agentmanager.framework.controller.AgentEventSseSerializer.isRemoteForwarded(event)) {
                return;
            }
            sink.next(Map.of(
                "type", "task_update", "id", tid,
                "state", "completed",
                "metadata", Map.of("thread_id", tid)
            ));
            sink.next(Map.of("type", "done"));
            sink.complete();
        }
    }

    /**
     * ① 同步版：携带确认结果恢复暂停的 agent（阻塞直至本轮完成）。
     * results: [{tool_call_id, confirmed, accept_rule}]
     * 返回最终回复。
     *
     * 注意：agent.call() 是阻塞 API，**不产出中间事件**，无事件扇出。
     * 长连接场景应使用 ② resumeWithConfirmStream（事件经 SessionEventBus 扇出到原 SSE 连接）。
     */
    public Map<String, Object> resumeWithConfirm(
            String threadId, String userId, List<Map<String, Object>> results) {
        return resumeWithConfirm(threadId, userId, results, null);
    }

    /**
     * 同步版（带请求级透传头）：confirm 是新的在线请求，捕获的透传头经
     * {@link ChatRequestHeaders} 随恢复上下文进 RuntimeContext（不存历史，见
     * mcp-chat-header-forward-design §6.5）；null = 无透传（A2A 等链路行为不变）。
     */
    public Map<String, Object> resumeWithConfirm(
            String threadId, String userId, List<Map<String, Object>> results,
            ChatRequestHeaders forwardHeaders) {
        var tid = threadId != null && !threadId.isEmpty() ? threadId : UUID.randomUUID().toString();
        var fullThreadId = makeThreadId(tid);
        log.info("[resume-confirm] start: threadId={}, userId={}, results={}", fullThreadId, userId, results.size());
        var confirmCtx = resolveConfirmContext(fullThreadId);   // 优先 state（无 TTL），回落 confirm_context
        var ctx = buildResumeContext(confirmCtx, fullThreadId, userId, forwardHeaders);
        var resumeMsg = buildResumeMsg(confirmCtx, results);

        io.agentscope.core.message.Msg result = null;
        if (confirmCtx.outputSchemaJson() != null && !confirmCtx.outputSchemaJson().isBlank()) {
            try {
                var schemaNode = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(confirmCtx.outputSchemaJson());
                result = io.agentmanager.framework.controller.StructuredEventBridge
                    .streamStructured(
                        getAgent(fullThreadId), List.of(resumeMsg), schemaNode, ctx, resolveActiveModel(ctx))
                    .filter(ev -> ev != null
                        && ev.getType() == io.agentscope.core.agent.EventType.AGENT_RESULT
                        && ev.getMessage() != null)
                    .map(io.agentscope.core.agent.Event::getMessage)
                    .last()
                    .block();
            } catch (Exception e) {
                log.warn("[resume-confirm] failed to parse persisted outputSchema for {}: {}",
                    fullThreadId, e.getMessage());
                result = getAgent(fullThreadId).call(List.of(resumeMsg), ctx).block();
            }
        } else {
            result = getAgent(fullThreadId).call(List.of(resumeMsg), ctx).block();
        }
        var responseText = result != null ? StageProgressParser.parse(result.getTextContent()).cleanText() : "";
        var structuredData = io.agentmanager.framework.controller.StructuredEventBridge.extractStructuredData(result);
        log.info("[resume-confirm] done: threadId={}, responseLen={}, hasStructured={}",
            fullThreadId, responseText.length(), structuredData != null);
        var out = new LinkedHashMap<String, Object>();
        out.put("response", responseText);
        out.put("thread_id", tid);
        if (structuredData != null) {
            out.put("structured_output", structuredData);
        }
        return out;
    }

    /**
     * ② 流式版：同上，但以事件流返回（供确认后事件流接口/单次流场景）。
     * 复用 forwardEvent 的事件转发（token/tool_call/tool_result/…/done）。
     *
     * DURABLE_SSE 架构：事件经 SessionEventBus 持久化 + 广播。
     * 保留此方法兼容 A2A 等不走 EventBus 的场景；Channel 流程应使用 ③ resumeWithConfirmEvents。
     */
    public Flux<Map<String, Object>> resumeWithConfirmStream(
            String threadId, String userId, List<Map<String, Object>> results) {
        var tid = threadId != null && !threadId.isEmpty() ? threadId : UUID.randomUUID().toString();
        var fullThreadId = makeThreadId(tid);

        log.info("[resume-confirm-stream] start: threadId={}, userId={}, results={}", fullThreadId, userId, results.size());

        return Flux.create(sink -> {
            try {
                var confirmCtx = resolveConfirmContext(fullThreadId);   // 优先 state（无 TTL），回落 confirm_context
                var ctx = buildResumeContext(confirmCtx, fullThreadId, userId, null);
                var resumeMsg = buildResumeMsg(confirmCtx, results);
                Flux<AgentEvent> eventFlux;
                if (confirmCtx.outputSchemaJson() != null && !confirmCtx.outputSchemaJson().isBlank()) {
                    try {
                        var schemaNode = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(confirmCtx.outputSchemaJson());
                        var effectiveReplyId = (confirmCtx.replyId() != null && !confirmCtx.replyId().isBlank())
                            ? confirmCtx.replyId() : UUID.randomUUID().toString();
                        eventFlux = io.agentmanager.framework.controller.StructuredEventBridge.adapt(
                            io.agentmanager.framework.controller.StructuredEventBridge.streamStructured(
                                getAgent(fullThreadId), List.of(resumeMsg), schemaNode, ctx, resolveActiveModel(ctx)),
                            tid, effectiveReplyId);
                    } catch (Exception e) {
                        log.warn("[resume-confirm-stream] failed to parse persisted outputSchema for {}: {}",
                            fullThreadId, e.getMessage());
                        eventFlux = getAgent(fullThreadId).streamEvents(List.of(resumeMsg), ctx);
                    }
                } else {
                    eventFlux = getAgent(fullThreadId).streamEvents(List.of(resumeMsg), ctx);
                }
                var upstream = eventFlux
                    .doOnNext(event -> forwardEvent(sink, event, tid, fullThreadId, confirmCtx.skills(), confirmCtx.systemPrompt(), confirmCtx.connectors()))
                    .doOnError(e -> {
                        log.error("[resume-confirm-stream] error: threadId={}, error={}", fullThreadId, e.getMessage(), e);
                        sink.next(Map.of("type", "error", "task_id", tid, "error", e.getMessage()));
                        sink.next(Map.of("type", "done"));
                        sink.complete();
                    })
                    .doOnComplete(() -> {
                        log.info("[resume-confirm-stream] done: threadId={}", fullThreadId);
                        if (!sink.isCancelled()) {
                            sink.complete();
                        }
                    })
                    .subscribe();
                sink.onDispose(upstream);
            } catch (ConfirmContextNotFoundException | ConfirmAlreadyConsumedException e) {
                log.warn("[resume-confirm-stream] rejected: threadId={}, error={}", fullThreadId, e.getMessage());
                // DB miss / 已消费：以 error 事件帧返回（与 confirm-stream 预检一致）
                sink.next(Map.of("type", "error", "task_id", tid, "error", e.getMessage()));
                sink.next(Map.of("type", "done"));
                sink.complete();
            }
        });
    }

    /**
     * ③ 原始事件流版：返回未经 forwardEvent 序列化的 AgentEvent 流，
     * 供 Controller 层写入 SessionEventBus 实现 DURABLE_SSE（断连不丢失，可重连续传）。
     *
     * <p>调用方负责：
     * <ul>
     *   <li>consumeConfirmContext（CAS 防重复确认）</li>
     *   <li>写入 EventBus + 订阅 EventBus → SSE</li>
     *   <li>租约生命周期管理</li>
     * </ul>
     *
     * @throws ConfirmContextNotFoundException DB 无此 session 的确认上下文
     * @throws ConfirmAlreadyConsumedException 该上下文已被消费
     */
    public Flux<AgentEvent> resumeWithConfirmEvents(
            String threadId, String userId, List<Map<String, Object>> results) {
        return resumeWithConfirmEvents(threadId, userId, results, null);
    }

    /**
     * 原始事件流版（带请求级透传头）：透传头经 {@link ChatRequestHeaders} 随恢复上下文进
     * RuntimeContext（mcp-chat-header-forward-design §6.5）；null = 无透传（行为不变）。
     */
    public Flux<AgentEvent> resumeWithConfirmEvents(
            String threadId, String userId, List<Map<String, Object>> results,
            ChatRequestHeaders forwardHeaders) {
        return resumeWithConfirmEvents(threadId, userId, results, forwardHeaders, null);
    }

    public Flux<AgentEvent> resumeWithConfirmEvents(
            String threadId, String userId, List<Map<String, Object>> results,
            ChatRequestHeaders forwardHeaders, String replyId) {
        var tid = threadId != null && !threadId.isEmpty() ? threadId : UUID.randomUUID().toString();
        var fullThreadId = makeThreadId(tid);

        log.info("[resume-confirm-events] start: threadId={}, userId={}, results={}", fullThreadId, userId, results.size());

        var confirmCtx = resolveConfirmContext(fullThreadId);
        var ctx = buildResumeContext(confirmCtx, fullThreadId, userId, forwardHeaders);
        var resumeMsg = buildResumeMsg(confirmCtx, results);
        if (confirmCtx.outputSchemaJson() != null && !confirmCtx.outputSchemaJson().isBlank()) {
            try {
                var schemaNode = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(confirmCtx.outputSchemaJson());
                var effectiveReplyId = (replyId != null && !replyId.isBlank())
                    ? replyId
                    : (confirmCtx.replyId() != null && !confirmCtx.replyId().isBlank()
                        ? confirmCtx.replyId() : UUID.randomUUID().toString());
                return io.agentmanager.framework.controller.StructuredEventBridge.adapt(
                    io.agentmanager.framework.controller.StructuredEventBridge.streamStructured(
                        getAgent(fullThreadId), List.of(resumeMsg), schemaNode, ctx, resolveActiveModel(ctx)),
                    tid, effectiveReplyId);
            } catch (Exception e) {
                log.warn("[resume-confirm-events] failed to parse persisted outputSchema for {}: {}",
                    fullThreadId, e.getMessage());
            }
        }
        return getAgent(fullThreadId).streamEvents(List.of(resumeMsg), ctx);
    }

    /** 构造携带 confirm_results metadata 的恢复消息（调用方已消费确认上下文） */
    private io.agentscope.core.message.Msg buildResumeMsg(ConfirmContext ctx, List<Map<String, Object>> results) {
        var confirmResults = new java.util.ArrayList<io.agentscope.core.event.ConfirmResult>();
        var allConfirmed = true;
        for (var r : results) {
            var toolCallId = (String) r.get("tool_call_id");
            var toolCall = ctx.toolCalls().get(toolCallId);   // 从缓存取原始 ToolUseBlock 实例
            if (toolCall == null) {
                throw new IllegalArgumentException("Unknown tool_call_id: " + toolCallId);
            }
            var confirmedObj = r.get("confirmed");
            var confirmed = Boolean.TRUE.equals(confirmedObj);
            if (!confirmed) allConfirmed = false;
            var acceptRule = Boolean.TRUE.equals(r.getOrDefault("accept_rule", false));
            // ConfirmResult(boolean, ToolUseBlock) — ✅ javap 确认；accept_rule 时用 3-arg 版本
            //（建议规则当前 P2：suggestedRules 在 PermissionDecision 上，先传空规则列表）
            confirmResults.add(acceptRule
                ? new io.agentscope.core.event.ConfirmResult(confirmed, toolCall, List.of())
                : new io.agentscope.core.event.ConfirmResult(confirmed, toolCall));
        }
        var meta = new java.util.HashMap<String, Object>();
        meta.put(io.agentscope.core.message.Msg.METADATA_CONFIRM_RESULTS, confirmResults);  // ✅ javap 确认常量
        // issue #264：恢复轮继承挂起轮的 skills 白名单。SkillFilterMiddleware 只读最后一条
        // USER 消息的 metadata.skills；恢复消息不回填就会静默回落全量技能。
        // null = 挂起轮未声明（不设白名单）；[] 同样写入（= 恢复轮仍无技能）。
        if (ctx.skills() != null) {
            meta.put(SkillFilterMiddleware.METADATA_SKILLS_KEY, ctx.skills());
        }
        if (ctx.systemPrompt() != null && !ctx.systemPrompt().isBlank()) {
            meta.put(TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY, ctx.systemPrompt());
        }
        if (ctx.connectors() != null) {
            meta.put(ConnectorToolFilterMiddleware.METADATA_CONNECTORS_KEY, ctx.connectors());
        }
        // 恢复消息文本需给出强终止信号：该工具调用已被人工批准并将立即执行，
        // 模型不得在工具真正返回后又重复调用（否则 HITL 每次批准都触发重试循环）。
        var text = allConfirmed
            ? "人工已批准上述工具调用，工具将立即执行。如果工具执行成功，请直接向用户汇报结果并结束流程，不得再次调用同一工具。"
            : "人工拒绝了上述工具调用，请不要执行，直接向用户说明。";
        return io.agentscope.core.message.Msg.builder()
            .name("user").role(io.agentscope.core.message.MsgRole.USER)
            .textContent(text)
            .metadata(meta)
            .build();
    }

    /**
     * 构建恢复执行的 RuntimeContext。
     *
     * Channel 流程（ChatStreamController）的会话经 ChatUiChannel 网关路由，
     * 网关按 peer 派生真实会话 key：userId=peer（如 debug-user_xxx），
     * sessionId=按会话确定性推导的 gw-hash（storeConfirmContext 按 canonicalKey 推导，
     * 不能依赖 AgentStartEvent.getSessionId()——该字段为 null）。
     * 恢复必须复用同一 (userId, sessionId) 才能命中网关会话中的 pending 工具调用，
     * 否则 SDK 在 (makeThreadId, vendorKey) 下加载不到上下文 → 全新推理丢失状态。
     *
     * 兼容（issue #87 PER_PEER 切换的升级窗口）：存量 confirm_context 行的
     * runtime_session_id 可能仍是 MAIN 形态的全进程共享 gw-hash——按 runtime_user_id
     * （=peer）重推导 PER_PEER 会话 id，覆盖升级瞬间挂起中的确认（新行天然携带新值）。
     *
     * A2A/invoke 流程（forwardEvent 直接 putConfirmContext，无网关路由）无此信息，
     * 回落 makeThreadId + 显式 userId（与触发侧一致）。
     */
    private RuntimeContext buildResumeContext(ConfirmContext confirmCtx, String fullThreadId,
                                              String userId, ChatRequestHeaders forwardHeaders) {
        RuntimeContext ctx;
        if (confirmCtx.runtimeSessionId() != null && confirmCtx.runtimeUserId() != null) {
            var runtimeSessionId = confirmCtx.runtimeSessionId();
            if (SessionKeyNamespace.LEGACY_SHARED_GW_SESSION_ID.equals(runtimeSessionId)) {
                runtimeSessionId = channelGatewaySessionId(confirmCtx.runtimeUserId());
            }
            ctx = RuntimeContext.builder()
                .sessionId(runtimeSessionId)
                .userId(io.agentmanager.framework.util.PathSafe.sanitize(confirmCtx.runtimeUserId()))
                .build();
        } else {
            ctx = RuntimeContext.builder().sessionId(fullThreadId)
                .userId(io.agentmanager.framework.util.PathSafe.sanitize(resolveUserId(userId))).build();
        }
        // 请求级透传头随行（mcp-chat-header-forward-design §6.5）：confirm 是新 HTTP 请求
        // 重新捕获的，仅本轮存活、不持久化；null/空集 = 行为与现状一致
        if (forwardHeaders != null && !forwardHeaders.headers().isEmpty()) {
            ctx = RuntimeContext.builder(ctx).put(ChatRequestHeaders.class, forwardHeaders).build();
        }
        return ctx;
    }

    // ===== 确认上下文（6.3.1；落库 ConfirmContextStore，跨副本可见）=====

    /** 确认上下文：一个 session 可能同时有多个待确认工具（12.1 批量 ASK）
     *  runtimeSessionId/runtimeUserId：Channel 流程经网关路由后的真实会话 key
     *  （sessionId=gw-hash、userId=peer）；A2A/普通流程为 null，回落 makeThreadId+vendorKey。
     *  skills：挂起轮的本轮技能白名单（issue #264；null=未声明、[]=无技能），
     *  恢复消息回填 metadata 供 SkillFilterMiddleware 继续收敛模型可见技能集。 */
    record ConfirmContext(
        Map<String, ToolUseBlock> toolCalls,
        String replyId,
        Instant createdAt,
        AtomicBoolean consumed,
        String runtimeSessionId,
        String runtimeUserId,
        List<String> skills,
        String systemPrompt,
        String outputSchemaJson,
        List<ConnectorSpec> connectors
    ) {
        ConfirmContext(Map<String, ToolUseBlock> toolCalls, String replyId, Instant createdAt,
                       AtomicBoolean consumed, String runtimeSessionId, String runtimeUserId) {
            this(toolCalls, replyId, createdAt, consumed, runtimeSessionId, runtimeUserId, null, null, null, null);
        }

        ConfirmContext(Map<String, ToolUseBlock> toolCalls, String replyId, Instant createdAt,
                       AtomicBoolean consumed, String runtimeSessionId, String runtimeUserId,
                       List<String> skills) {
            this(toolCalls, replyId, createdAt, consumed, runtimeSessionId, runtimeUserId, skills, null, null, null);
        }

        ConfirmContext(Map<String, ToolUseBlock> toolCalls, String replyId, Instant createdAt,
                       AtomicBoolean consumed, String runtimeSessionId, String runtimeUserId,
                       List<String> skills, String systemPrompt) {
            this(toolCalls, replyId, createdAt, consumed, runtimeSessionId, runtimeUserId, skills, systemPrompt, null, null);
        }

        ConfirmContext(Map<String, ToolUseBlock> toolCalls, String replyId, Instant createdAt,
                       AtomicBoolean consumed, String runtimeSessionId, String runtimeUserId,
                       List<String> skills, String systemPrompt, String outputSchemaJson) {
            this(toolCalls, replyId, createdAt, consumed, runtimeSessionId, runtimeUserId, skills, systemPrompt,
                outputSchemaJson, null);
        }
    }

    /** 序列化 tool_calls → [{id, name, input}] JSON（confirm_context 表存储形态，SPIKE S1） */
    private static List<Map<String, Object>> toolCallsJson(List<ToolUseBlock> calls) {
        return calls.stream().map(tc -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", tc.getId());
            m.put("name", tc.getName());
            m.put("input", tc.getInput());
            return m;
        }).toList();
    }

    /**
     * Channel 流程存储确认上下文（ChatStreamController 调用；rawSessionId 经 makeThreadId 补全前缀）。
     * Channel 会话经 ChatUiChannel 网关路由（issue #87 起切 PER_PEER），真实会话 key 为
     * (userId=peer, sessionId=gw-hash)：
     *  - sessionId 由网关按 canonicalKey 确定性推导（PER_PEER：每会话独立 gw-hash，
     *    见 {@link #channelGatewaySessionId(String)}；4db16ba~#87 修复前的 MAIN 形态
     *    为全进程共享 gw-3f20f08c5499，存量行由 V9 迁移重键、在途确认由
     *    buildResumeContext 兼容翻译）
     *  - userId 即 peer（= rawSessionId，如 debug-user_mt1xxx）
     * HITL 恢复必须复用该组合才能命中 pending 工具调用（见 buildResumeContext）。
     */
    public void storeConfirmContext(String rawSessionId, io.agentscope.core.event.AgentEvent event) {
        storeConfirmContext(rawSessionId, event, null);
    }

    /**
     * Channel 流程存储确认上下文（带本轮 skills 白名单）。
     *
     * <p>issue #264：ConfirmContext 落库原轮 skills，恢复段 buildResumeMsg 把名单回填进
     * 恢复消息 metadata——SkillFilterMiddleware 从最后一条 USER 消息读取，恢复轮因此继承
     * 挂起轮的能力边界，而不是静默回落全量技能。
     *
     * @param skills 本轮可用技能列表；null = 未声明（不设白名单），[] = 显式无技能
     */
    public void storeConfirmContext(String rawSessionId,
                                    io.agentscope.core.event.AgentEvent event,
                                    List<String> skills) {
        storeConfirmContext(rawSessionId, event, skills, null);
    }

    public void storeConfirmContext(String rawSessionId,
                                    io.agentscope.core.event.AgentEvent event,
                                    List<String> skills,
                                    String systemPrompt) {
        storeConfirmContext(rawSessionId, event, skills, systemPrompt, null, null);
    }

    public void storeConfirmContext(String rawSessionId,
                                    io.agentscope.core.event.AgentEvent event,
                                    List<String> skills,
                                    String systemPrompt,
                                    String outputSchemaJson) {
        storeConfirmContext(rawSessionId, event, skills, systemPrompt, outputSchemaJson, null);
    }

    public void storeConfirmContext(String rawSessionId,
                                    io.agentscope.core.event.AgentEvent event,
                                    List<String> skills,
                                    String systemPrompt,
                                    String outputSchemaJson,
                                    List<ConnectorSpec> connectors) {
        if (event instanceof RequireUserConfirmEvent e) {
            var fullThreadId = makeThreadId(rawSessionId);
            var gwSessionId = channelGatewaySessionId(rawSessionId);
            log.info("[HITL] storeConfirmContext: rawSessionId={}, fullThreadId={}, gatewaySessionId={}, replyId={}, tools={}, skills={}",
                rawSessionId, fullThreadId, gwSessionId, e.getReplyId(),
                e.getToolCalls().stream().map(tc -> tc.getName()).toList(), skills);
            putConfirmContext(fullThreadId, e, gwSessionId, rawSessionId, skills, systemPrompt,
                outputSchemaJson, connectors);
        }
    }

    /**
     * 复刻 HarnessGateway 的网关会话 id 派生（PER_PEER 形态，issue #87）：
     * sessionId = "gw-" + SHA-256(canonicalKey) 前 6 字节 hex 形式（12 字符）。
     * Channel 通道走 ChatUiChannel.perPeer()（DmScope.PER_PEER、globalDefaultAgentId=main），
     * 路由层 DM 上下文 room=peerId，MsgContext.canonicalKey()
     * = "chatui|r:{peerId}|x:agentId=main"（extra 按 key 排序）——每会话独立，
     * SDK 网关 turn 闸门（LocalSessionTurnGate 每key一把）随之按会话互斥。
     * peerId 须与 ChatStreamController 传入 ChatUiRequest.withPeer 的值一致（PathSafe 后）。
     */
    public String channelGatewaySessionId(String peerId) {
        return SessionKeyNamespace.channelGatewaySessionId(peerId);
    }

    /**
     * Channel 链路的会话 slot 键（agent_state / session_message 的复合键形态）：
     * {@code peer + ":" + channelGatewaySessionId(peer)}，即网关 RuntimeContext
     * （userId=peer、sessionId=gw-hash）经 {@link SessionMessageArchiveStateStore#slotKey}
     * 归一后的结果。入口侧用户提问前置归档据此定位 turn 末 write-through 的同一行。
     */
    public String channelSlotKey(String peerId) {
        return SessionMessageArchiveStateStore.slotKey(peerId, channelGatewaySessionId(peerId));
    }

    /** 缓存待确认上下文（forwardEvent 收到 RequireUserConfirmEvent 时调用；A2A/普通流程，无网关路由信息） */
    void putConfirmContext(String sessionId, RequireUserConfirmEvent event) {
        putConfirmContext(sessionId, event, null, null);
    }

    /**
     * 落库待确认上下文（可携带 Channel 网关真实会话 key；同 session 新 ASK 覆盖旧条目）。
     *
     * <p>幽灵卡抑制（travel-fulfillment F20）：本 SDK 版本 PROPAGATE 会把子 ask 转发进
     * 父流，被本方法原样落成 confirm_key='local' 行——但走 local 行的确认不转发远程任务
     * （member 收不到 resume，子任务永久挂起），远程行 task:{task_id} 才是唯一有效决策
     * 路由。ask 的 tool_call_id 与任一未消费远程行锚点 tool_calls 对撞即视为转发幽灵，
     * 跳过落库；远程行尚未落地（Bridge 轮询滞后）时由 Bridge 落卡侧对撞清理兜底。
     */
    void putConfirmContext(String sessionId, RequireUserConfirmEvent event,
                           String runtimeSessionId, String runtimeUserId) {
        putConfirmContext(sessionId, event, runtimeSessionId, runtimeUserId, null);
    }

    /**
     * 落库待确认上下文（可携带 Channel 网关真实会话 key 与本轮 skills；同 session 新 ASK 覆盖旧条目）。
     *
     * @param skills 本轮可用技能列表；由恢复段再次挂起时沿用（issue #264），null=未声明
     */
    void putConfirmContext(String sessionId, RequireUserConfirmEvent event,
                           String runtimeSessionId, String runtimeUserId, List<String> skills) {
        putConfirmContext(sessionId, event, runtimeSessionId, runtimeUserId, skills, null);
    }

    void putConfirmContext(String sessionId, RequireUserConfirmEvent event,
                           String runtimeSessionId, String runtimeUserId, List<String> skills,
                           String systemPrompt) {
        putConfirmContext(sessionId, event, runtimeSessionId, runtimeUserId, skills, systemPrompt, null);
    }

    void putConfirmContext(String sessionId, RequireUserConfirmEvent event,
                           String runtimeSessionId, String runtimeUserId, List<String> skills,
                           String systemPrompt, String outputSchemaJson) {
        putConfirmContext(sessionId, event, runtimeSessionId, runtimeUserId, skills, systemPrompt,
            outputSchemaJson, null);
    }

    void putConfirmContext(String sessionId, RequireUserConfirmEvent event,
                           String runtimeSessionId, String runtimeUserId, List<String> skills,
                           String systemPrompt, String outputSchemaJson, List<ConnectorSpec> connectors) {
        if (isPropagatedRemoteAsk(sessionId, event.getToolCalls())) {
            log.info("[HITL] suppress ghost local confirm (PROPAGATE'd remote ask, ids={}) — "
                    + "remote row task:{{task_id}} is the only valid decision route (F20)",
                event.getToolCalls().stream().map(io.agentscope.core.message.ToolUseBlock::getId).toList());
            return;
        }
        if (connectors != null) {
            confirmContextStore.put(sessionId,
                toolCallsJson(event.getToolCalls()), event.getReplyId(), runtimeSessionId, runtimeUserId,
                skills, systemPrompt, outputSchemaJson, connectors);
        } else if (outputSchemaJson != null && !outputSchemaJson.isBlank()) {
            confirmContextStore.put(sessionId,
                toolCallsJson(event.getToolCalls()), event.getReplyId(), runtimeSessionId, runtimeUserId,
                skills, systemPrompt, outputSchemaJson);
        } else if (systemPrompt != null && !systemPrompt.isBlank()) {
            confirmContextStore.put(sessionId,
                toolCallsJson(event.getToolCalls()), event.getReplyId(), runtimeSessionId, runtimeUserId,
                skills, systemPrompt);
        } else {
            confirmContextStore.put(sessionId,
                toolCallsJson(event.getToolCalls()), event.getReplyId(), runtimeSessionId, runtimeUserId,
                skills);
        }
    }

    /**
     * F20 幽灵判据：ask 的任一 tool_call_id 出现在会话未消费远程行的 remote_task.tool_calls
     * 锚点（{id, name, input}）中。
     *
     * <p>sessionId 形态（CR P1-1）：调用方传 fullThreadId（租户前缀长键），而 Bridge 落卡
     * 键为 canonicalSid（Channel 链路 = 前端 raw sid，比 fullThreadId 短）——前缀兼容 SQL
     * 只覆盖"查询键 ≤ 存储键"方向，长键查短键行三谓词全不命中。故按 fullThreadId 与
     * strip 前缀后的 raw sid 各查一次，双形态都覆盖。
     *
     * <p>全程 fail-soft：判据失效即照常落库（行为回退到现状，不会因去重逻辑阻断真实本地
     * ask；Bridge 落卡侧对撞清理兜底最迟 ~5s 收口）。
     */
    private boolean isPropagatedRemoteAsk(String sessionId, List<io.agentscope.core.message.ToolUseBlock> calls) {
        if (calls == null || calls.isEmpty()) {
            return false;
        }
        var ids = calls.stream()
            .map(io.agentscope.core.message.ToolUseBlock::getId)
            .filter(id -> id != null && !id.isBlank())
            .collect(java.util.stream.Collectors.toSet());
        if (ids.isEmpty()) {
            return false;
        }
        try {
            for (var sid : distinctLookupSids(sessionId)) {
                for (var row : confirmContextStore.findUnconsumedRemote(sid)) {
                    if (isGhostMatch(row, ids)) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[HITL] ghost-ask detection failed (fail-open): {}", e.getMessage());
        }
        return false;
    }

    /** 查询键去重集：fullThreadId + strip 租户前缀后的 raw sid（相同则单元素） */
    private List<String> distinctLookupSids(String fullThreadId) {
        var sids = new LinkedHashSet<String>();
        sids.add(fullThreadId);
        try {
            sids.add(stripTenantPrefix(fullThreadId));
        } catch (Exception e) {
            log.debug("[HITL] strip tenant prefix failed: {}", e.getMessage());
        }
        return List.copyOf(sids);
    }

    /** 锚点对撞：行的 remote_task.tool_calls 任一 id 命中 ask ids 即视为转发幽灵 */
    private static boolean isGhostMatch(ConfirmContextStore.PendingConfirm row, java.util.Set<String> ids) {
        if (!(row.remoteTask() != null && row.remoteTask().get("tool_calls") instanceof List<?> tcs)) {
            return false;
        }
        for (var tc : tcs) {
            if (tc instanceof Map<?, ?> m && m.get("id") instanceof String s
                    && !s.isBlank() && ids.contains(s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 预检确认可用性（confirm-stream 端点先查后流）。
     *
     * <p>两条来源任一可用即通过：
     * <ol>
     *   <li><b>AgentState</b>（首选）：存在 ASKING 工具即表示该轮仍挂起，与会话同寿命，
     *       不受 confirm_context 的 30 分钟 TTL 限制——修复了"确认卡放置超时后必然 404"的问题</li>
     *   <li><b>confirm_context</b>（兜底）：老会话或 state 尚未写入时的既有路径</li>
     * </ol>
     * 两者皆无 → 404 {@code confirm_context_not_found}（语义保持：确实没有可确认的挂起工具）。
     */
    public void checkConfirmAvailable(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);   // 补全 tenant 前缀，与 putConfirmContext 存储 key 一致
        log.debug("[HITL] checkConfirmAvailable: sessionId={}, fullThreadId={}", sessionId, fullThreadId);
        if (agentStateReader != null && loadConfirmContextFromState(fullThreadId) != null) {
            log.debug("[HITL] checkConfirmAvailable: satisfied by agent_state for {}", fullThreadId);
            return;
        }
        confirmContextStore.checkAvailable(fullThreadId);
    }

    /**
     * 会话是否挂起待人工确认（ASKING）。双源任一命中即视为挂起：
     * <ol>
     *   <li><b>AgentState</b>（SDK 权威源）：存在 ASKING 工具即该轮仍挂起，与会话同寿命；</li>
     *   <li><b>confirm_context</b>（兜底源）：state 尚未写入或写入失败时的待确认行。</li>
     * </ol>
     *
     * <p>用途：{@code /threads/chat} 入口预检（issue #47/#48）。ASKING 态下的普通消息会被
     * SDK 在 turn 入口拒绝（{@code doCallInner} 抛 "ASKING state ... cannot proceed"），但
     * 拒绝原因的 error 帧与 AGENT_END 正常收尾存在时序竞态——AGENT_END 先经 endTurn
     * &rarr; closeSession 关流，迟到的 error 帧落在已关闭 session 上被丢弃，客户端拿到零帧
     * 空响应。入口预检直接拒绝后 SDK 路径不再触达，竞态消除。
     *
     * <p>fail-soft：两源读失败都按未挂起处理（放行，由 SDK 拒绝路径兜底）——可观测性降级
     * 但不阻断对话，与 {@link SessionKeyResolver} 的降级取向一致。
     */
    public boolean hasPendingConfirm(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);
        // confirm 行先查（索引命中 LIMIT 1）：命中即免掉 agent_state 全量读 + 整包 JSON
        // 解析（HITL 活跃会话是预检延迟敏感面）。未命中再落 state 扫描——确认卡被 TTL
        // 清理后仍可从 state 恢复判定的兜底。两源任一命中即为挂起，与旧顺序语义等价。
        if (confirmContextStore.findPending(fullThreadId).isPresent()) {
            return true;
        }
        return agentStateReader != null
            && !agentStateReader.loadAskingSnapshot(fullThreadId, stripTenantPrefix(fullThreadId)).isEmpty();
    }

    /** DB CAS 取出并标记已消费（防重复确认 → 409） */
    ConfirmContext consumeConfirmContext(String sessionId) {
        log.debug("[HITL] consumeConfirmContext: sessionId={}", sessionId);
        var row = confirmContextStore.consume(sessionId);
        var toolCalls = new LinkedHashMap<String, ToolUseBlock>();
        for (var tc : row.toolCalls()) {
            toolCalls.put(tc.getId(), tc);
        }
        return new ConfirmContext(toolCalls, row.replyId(), Instant.now(),
            new AtomicBoolean(true), row.runtimeSessionId(), row.runtimeUserId(), row.skills(), row.systemPrompt(),
            row.outputSchemaJson(), row.connectors());
    }

    /**
     * 从 AgentState 重建确认上下文（HITL 恢复的首选路径）。
     *
     * <p>官方 SDK 2.0.3 把 ASKING 的 ToolUseBlock 与其 replyId 持久化在 state 里，
     * 因此即使 confirm_context 行已被 TTL 清理，仍可恢复执行——这是"确认卡长期可操作"的基础。
     *
     * <p>实现要点（对齐 docs/history-agentstate-design.md §8-1/8-2 的修复）：
     * <ul>
     *   <li><b>state 只读一份</b>：agent_state 的 session_id 是 {@code peer:canonicalKey} 形态，
     *       fullThreadId（{@code tenant__peer}）恒不命中——按候选顺序 (fullThreadId, peer)
     *       一次读取，asking/identity/replyId 全部从同一份快照派生，不再逐项重查</li>
     *   <li><b>replyId 同源取出</b>：此前按 fullThreadId 重查恒为空串，SDK 只能兜底生成，
     *       与升级 2.0.3 的目标相悖</li>
     * </ul>
     *
     * @return 重建的确认上下文；state 中无 ASKING 工具时返回 null（调用方回落 confirm_context）
     */
    private ConfirmContext loadConfirmContextFromState(String fullThreadId) {
        if (agentStateReader == null) {
            return null;
        }
        var snapshot = agentStateReader.loadAskingSnapshot(fullThreadId, stripTenantPrefix(fullThreadId));
        if (snapshot.isEmpty()) {
            return null;
        }
        log.info("[HITL] loadConfirmContextFromState: threadId={}, tools={}, replyId={}, gwSession={}, peer={}",
            fullThreadId, snapshot.toolUseBlocks().keySet(), snapshot.replyId(),
            snapshot.identity().get("session_id"), snapshot.identity().get("user_id"));
        return new ConfirmContext(
            snapshot.toolUseBlocks(),
            snapshot.replyId(),
            Instant.now(),
            new AtomicBoolean(true),
            snapshot.identity().get("session_id"),
            snapshot.identity().get("user_id"));
    }

    /** 去掉 tenant 前缀（{@code slug__threadId} → {@code threadId}） */
    private String stripTenantPrefix(String fullThreadId) {
        var prefix = tenantPrefix.replace("/", "-") + "__";
        return fullThreadId.startsWith(prefix) ? fullThreadId.substring(prefix.length()) : fullThreadId;
    }

    /**
     * 取得恢复所需的确认上下文。**参数完整性优先**：
     *
     * <ol>
     *   <li>先读 confirm_context 表（非破坏性 {@code findPending}）：该表的 toolCalls 来自
     *       {@code RequireUserConfirmEvent}，**携带完整工具参数**；</li>
     *   <li>表无行（已 TTL 清理 / 老会话）时回落 AgentState 重建。</li>
     * </ol>
     *
     * <p><b>为什么不能反过来</b>（2026-09-19 修复，e2e-ci-plan §11.3 D1）：SDK 持久化到
     * agent_state 的 assistant {@code tool_use.input} 在 ASKING 态**恒为空对象**，
     * 而 state 路径此前被优先使用——用它重建出的 ToolUseBlock 参数为空，导致恢复执行时
     * 工具收到空参数（如 {@code argument "content" is null}）而失败。实测：挂起时
     * permission_ask 与 confirm_context 的参数都完好，唯独 state 里是 {@code {}}。
     *
     * <p>两路都命中时：表内参数为权威；仅当表中某 toolCallId 参数为空而 state 有值
     * （反向异常）才以 state 补齐。取用后把表行标记已消费，保证二次提交得到 409。
     *
     * @throws ConfirmContextNotFoundException 两处都找不到挂起的 ASKING 工具
     */
    private ConfirmContext resolveConfirmContext(String fullThreadId) {
        var fromState = loadConfirmContextFromState(fullThreadId);
        var fromTable = confirmContextStore.findPending(fullThreadId).orElse(null);

        if (fromTable != null) {
            var tools = new LinkedHashMap<String, io.agentscope.core.message.ToolUseBlock>();
            for (var tc : fromTable.toolCalls()) {
                tools.put(tc.getId(), enrichWithStateInput(tc, fromState));
            }
            // state 有额外挂起工具（表行覆盖不全）时并入，避免漏确认项
            if (fromState != null) {
                fromState.toolCalls().forEach(tools::putIfAbsent);
            }
            try {
                confirmContextStore.consume(fullThreadId);   // 二次提交 → 409 already processed
            } catch (Exception e) {
                log.debug("[HITL] confirm_context consume skipped for {}: {}", fullThreadId, e.getMessage());
            }
            String replyId = fromTable.replyId() != null && !fromTable.replyId().isBlank()
                ? fromTable.replyId()
                : (fromState != null ? fromState.replyId() : "");
            // 恢复身份（Channel 流程的 gw sessionId + peer）优先取表行：storeConfirmContext 在
            // permission_ask 广播前同步落库，恒可用；state 快照要等 ask 段收尾（AGENT_END 处理）
            // 才落库，confirm 抢到锁后立即读时 fromState 可能为 null——取 state 身份会得到
            // null → buildResumeContext 回落 fullThreadId 兜底槽 → 空会话恢复丢全部上下文
            //（e2e R5/工具插件 ask 批准实测）。A2A 流程表行身份为 null，回落 state（行为不变）。
            var runtimeSid = fromTable.runtimeSessionId() != null && !fromTable.runtimeSessionId().isBlank()
                ? fromTable.runtimeSessionId()
                : (fromState != null ? fromState.runtimeSessionId() : null);
            var runtimeUid = fromTable.runtimeUserId() != null && !fromTable.runtimeUserId().isBlank()
                ? fromTable.runtimeUserId()
                : (fromState != null ? fromState.runtimeUserId() : null);
            log.info("[HITL] resolveConfirmContext: table hit (complete params) for {}, tools={}, replyId={}",
                fullThreadId, tools.keySet(), replyId);
            return new ConfirmContext(tools, replyId, Instant.now(), new AtomicBoolean(true),
                runtimeSid, runtimeUid, fromTable.skills(), fromTable.systemPrompt(), fromTable.outputSchemaJson(),
                fromTable.connectors());
        }

        if (fromState != null) {
            log.info("[HITL] resolveConfirmContext: state fallback for {} (table empty — params may be incomplete)",
                fullThreadId);
            return fromState;
        }
        log.debug("[HITL] no ASKING tools in state for {}, falling back to confirm_context", fullThreadId);
        return consumeConfirmContext(fullThreadId);
    }

    /** 表内参数为空时用 state 的同 id 参数补齐（防御性：state 参数通常为空，仅在反向异常时生效） */
    private io.agentscope.core.message.ToolUseBlock enrichWithStateInput(
            io.agentscope.core.message.ToolUseBlock fromTable, ConfirmContext fromState) {
        if (fromState == null || fromTable.getInput() == null || !fromTable.getInput().isEmpty()) {
            return fromTable;
        }
        var stateTool = fromState.toolCalls().get(fromTable.getId());
        if (stateTool == null || stateTool.getInput() == null || stateTool.getInput().isEmpty()) {
            return fromTable;
        }
        log.info("[HITL] enriching tool {} input from agent_state ({} keys)",
            fromTable.getId(), stateTool.getInput().size());
        // content 同步取 state 侧完整参数 JSON：content 只用于 ToolValidator 校验，
        // 若保留表侧空参数的 "{}" 会误报 'Parameter validation failed ... missing'
        return new io.agentscope.core.message.ToolUseBlock(
            fromTable.getId(), fromTable.getName(), stateTool.getInput(),
            stateTool.getContent() != null ? stateTool.getContent() : fromTable.getContent(),
            fromTable.getMetadata(), fromTable.getState());
    }

    /** 清理确认上下文（供测试/运维使用；恢复完成后不主动清理——保留 consumed 条目以正确返回 409，且同 session 新 ASK 会覆盖） */
    void removeConfirmContext(String sessionId) {
        confirmContextStore.delete(makeThreadId(sessionId));
    }

    /**
     * 恢复段沿用挂起轮的技能白名单（issue #264）：优先读本地未消费行；行已被 CAS
     * 消费时回落同键最近一条已消费本地行。两处都无 → null（不设白名单，存量语义）。
     *
     * <p>用途：Channel confirm 恢复段再次触发 permission_ask 时，把原轮名单继续落库，
     * 避免第二层恢复丢失白名单。仅在 HITL 低频路径调用，不做缓存。
     */
    public List<String> pendingTurnSkills(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);
        var pending = confirmContextStore.findPending(fullThreadId, ConfirmContextStore.LOCAL_KEY);
        if (pending.isPresent()) {
            return pending.get().skills();
        }
        return confirmContextStore.findLastConsumedLocal(fullThreadId)
            .map(ConfirmContextStore.PendingConfirm::skills)
            .orElse(null);
    }

    public String pendingTurnSystemPrompt(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);
        var pending = confirmContextStore.findPending(fullThreadId, ConfirmContextStore.LOCAL_KEY);
        if (pending.isPresent()) {
            return pending.get().systemPrompt();
        }
        return confirmContextStore.findLastConsumedLocal(fullThreadId)
            .map(ConfirmContextStore.PendingConfirm::systemPrompt)
            .orElse(null);
    }

    public List<ConnectorSpec> pendingTurnConnectors(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);
        var pending = confirmContextStore.findPending(fullThreadId, ConfirmContextStore.LOCAL_KEY);
        if (pending.isPresent()) {
            return pending.get().connectors();
        }
        return confirmContextStore.findLastConsumedLocal(fullThreadId)
            .map(ConfirmContextStore.PendingConfirm::connectors)
            .orElse(null);
    }

    public String pendingTurnOutputSchema(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);
        var pending = confirmContextStore.findPending(fullThreadId, ConfirmContextStore.LOCAL_KEY);
        if (pending.isPresent()) {
            return pending.get().outputSchemaJson();
        }
        return confirmContextStore.findLastConsumedLocal(fullThreadId)
            .map(ConfirmContextStore.PendingConfirm::outputSchemaJson)
            .orElse(null);
    }

    /**
     * 查询待确认上下文（status 端点/观察者 probe 用，返回前端 pendingConfirm 词表或 null）。
     *
     * <p>取 {@link ConfirmContextStore#findHeadPending}（任意 confirm_key 的 FIFO 最早未消费行，
     * 与 history 的 pendingConfirm 同口径）：远程行（Bridge 落卡）不在父 state，若只查 local
     * 会导致 Debug Console 刷新恢复拿不到待确认卡，且 tail 观察者 probe 把远程挂起误判为
     * interrupted（本应与 HITL 暂停同为"可正常关流"）。远程行 additive 附
     * {@code confirm_key}/{@code remote_task}，确认端点凭 confirmKey 路由到远程任务。
     *
     * <p>注意与 {@link #hasPendingConfirm}（对话入口预检）的语义分工：后者只认 local——
     * 远程挂起时父 turn 已结束，用户新消息照常进入新 turn（Bridge 唤醒走抢租约重试）。
     */
    public Map<String, Object> findPendingConfirm(String sessionId) {
        var fullThreadId = makeThreadId(sessionId);
        return confirmContextStore.findHeadPending(fullThreadId)
            .map(p -> {
                var m = new LinkedHashMap<String, Object>();
                // 远程行（Bridge 落卡）reply_id 恒为 NULL——Map.copyOf 不接受 null 值，
                // 判空回落空串（与 ThreadController.pendingConfirmPayload 同口径）
                m.put("reply_id", p.replyId() != null ? p.replyId() : "");
                m.put("tools", p.toolsJson());
                m.put("created_at", p.createdAt() != null ? p.createdAt().toString() : "");
                if (p.isRemote()) {
                    m.put("confirm_key", p.confirmKey());
                    m.put("remote_task", p.remoteTask());
                }
                return Map.<String, Object>copyOf(m);
            })
            .orElse(null);
    }

    /** 确认上下文不存在或已过期（404 → confirm_context_not_found，12.5） */
    public static class ConfirmContextNotFoundException extends RuntimeException {
        public ConfirmContextNotFoundException(String sessionId) {
            super("confirm_context_not_found: session '" + sessionId
                + "' not found or confirm context expired");
        }
    }

    /** 确认已被处理（409 → confirm_already_consumed，DB CAS 防重复，12.5） */
    public static class ConfirmAlreadyConsumedException extends RuntimeException {
        public ConfirmAlreadyConsumedException(String sessionId) {
            super("confirm_already_consumed: session '" + sessionId + "' already processed");
        }
    }

    /** 仅当 value 非 null 时写入 map，避免 Map.of 抛 NPE */
    private static void putIfNotNull(Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    /** 构造带 reply_id/block_id 的块级事件 Map */
    private static Map<String, Object> blockEvent(String type, String tid, String replyId, String blockId) {
        var m = new LinkedHashMap<String, Object>();
        m.put("type", type);
        m.put("task_id", tid);
        putIfNotNull(m, "reply_id", replyId);
        putIfNotNull(m, "block_id", blockId);
        return m;
    }
}
