package io.agentmanager.framework.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.agentmanager.framework.connector.ConnectorException;
import io.agentmanager.framework.connector.ConnectorMaterial;
import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentmanager.framework.connector.DynamicConnectorService;
import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.RemoteConfirmBridge;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.TurnLeaseGuard;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentmanager.framework.service.TurnToolSummaryTracker;
import reactor.core.publisher.Flux;

/**
 * HITL 确认端点（业务能力，独立于 Debug 页面，见 docs/hitl-permission-plan.md 6.3）。
 *
 * <ul>
 *   <li>POST /threads/{sessionId}/confirm —— 携带确认决策恢复 agent，同步返回恢复执行后的最终回复</li>
 *   <li>POST /threads/{sessionId}/confirm-stream —— 恢复执行的事件流式下发（DURABLE_SSE：事件经 EventBus
 *       持久化 + 广播，SSE 断连后可通过 GET /subscribe 重连续传）</li>
 * </ul>
 *
 * <p>错误码（12.5）：缓存 miss → 404 {@code confirm_context_not_found}；重复确认（CAS 防护）→ 409
 * {@code confirm_already_consumed}；confirm-stream 预检失败以 error SSE 帧返回。
 *
 * <p>多行消费路由（V7，travel-fulfillment 设计 §5.4）：请求体可选 {@code confirmKey}，
 * 缺省 {@code 'local'}——默认消费本地行（现状语义零回归）；{@code task:{task_id}} 等远程键
 * 走 {@link RemoteConfirmBridge#routeDecision}（approve→ALLOW、reject→DENY 调子任务
 * {@code POST /tasks/{id}/resume}），<b>不</b>走父 state 恢复、不抢本会话 turn 租约
 * （唤醒汇总 turn 由 Bridge 自行抢租约驱动）。
 *
 * <p>执行权语义：confirm 恢复 = 新执行段，两侧端点都先带超时排队抢 turn 租约。chat 侧
 * permission_ask 后租约要到 turn 收尾（AGENT_END 处理）才释放——保证 ASKING 快照先落库，
 * confirm 撞进这个收尾窗口时排队等一拍即可；超时仍抢不到（并发确认/新消息正在执行）→
 * 409 turn_in_progress / error 帧 turn_in_progress。
 */
@RestController
@RequestMapping("/threads/{sessionId}")
public class ConfirmController {

    private static final Logger log = LoggerFactory.getLogger(ConfirmController.class);

    /** 抢锁排队上限：覆盖 ask 段收尾尾部时延（百毫秒级）绰绰有余，又不在长 turn 上久挂 */
    private static final java.time.Duration ACQUIRE_WAIT = java.time.Duration.ofSeconds(10);

    private final AgentRuntimeService runtimeService;
    private final TurnLeaseStore turnLeaseStore;
    private final SessionEventBus eventBus;
    private final SessionUserStore sessionUserStore;
    private final McpToolRegistrar mcpToolRegistrar;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DynamicConnectorService dynamicConnectorService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.config.StageProgressConfig stageProgressConfig;
    private final RemoteConfirmBridge remoteConfirmBridge;

    /** 会话消息轨存储：confirm 恢复 turn 失败留痕（字段注入 required=false，单测直接 new 时为 null） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.SessionMessageStore sessionMessageStore;

    /**
     * 单轮停止监视（docs/turn-stop-design.md）：confirm 恢复段是新的执行段，必须与
     * {@code /threads/chat} 一样登记 turn_intent（租约到手前，供跨副本 stop 在首个事件前
     * 解析 replyId）与 TurnStopWatcher（租约到手后，供 interrupt 投递）；终态统一注销。
     * 字段注入 required=false，单测直接 new 时为 null（停止能力旁路，行为同旧版）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.TurnStopWatcher turnStopWatcher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.TurnIntentStore turnIntentStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.config.TurnStopSettings turnStopSettings;

    /**
     * 沙箱生命周期管理器（sandbox-pool-opensandbox-design §4.4 turn 挂钩；字段注入
     * required=false 避免改动构造调用点，单测直接 new 时为 null）。null = lifecycle 旁路。
     * confirm 恢复段是 turn 边界：开始重注册（清 holdUntil）、终态注销+终刷、ask 挂起重新计窗。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager sandboxLifecycle;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.FileDeliveryService fileDeliveryService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.FileAssetStore fileAssetStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.SandboxOutputAutoPresenter sandboxOutputAutoPresenter;

    private static final int TOOL_RESULT_BUFFER_MAX = 64 * 1024;
    private static final com.fasterxml.jackson.databind.ObjectMapper FILE_JSON =
        new com.fasterxml.jackson.databind.ObjectMapper();

    /** Spring 装配入口（含远程确认桥） */
    @org.springframework.beans.factory.annotation.Autowired
    public ConfirmController(AgentRuntimeService runtimeService,
                             TurnLeaseStore turnLeaseStore,
                             SessionEventBus eventBus,
                             SessionUserStore sessionUserStore,
                             McpToolRegistrar mcpToolRegistrar,
                             RemoteConfirmBridge remoteConfirmBridge) {
        this.runtimeService = runtimeService;
        this.turnLeaseStore = turnLeaseStore;
        this.eventBus = eventBus;
        this.sessionUserStore = sessionUserStore;
        this.mcpToolRegistrar = mcpToolRegistrar;
        this.remoteConfirmBridge = remoteConfirmBridge;
    }

    /** 本地行 confirmKey 的判定（多行消费路由：非 local 即远程键） */
    private static boolean isRemoteKey(String confirmKey) {
        return !io.agentmanager.framework.service.ConfirmContextStore.LOCAL_KEY
            .equals(normalizeConfirmKey(confirmKey));
    }

    private static String normalizeConfirmKey(String confirmKey) {
        return confirmKey == null || confirmKey.isBlank()
            ? io.agentmanager.framework.service.ConfirmContextStore.LOCAL_KEY
            : confirmKey.trim();
    }

    /**
     * TOOL_CALL_START 命中工具配置（MCP App ui 映射 / direct_return 直返）时，序列化携带对应元数据
     * （同 ChatStreamController）。无 ui、非直返的工具返回 null，payload 保持原词表。
     */
    private String payloadForEvent(io.agentscope.core.event.AgentEvent event, String sessionId) {
        if (event instanceof io.agentscope.core.event.ToolCallStartEvent tc) {
            var meta = mcpToolRegistrar.resolveToolCallMeta(tc.getToolCallName());
            if (meta != null) {
                return AgentEventSseSerializer.payload(event, sessionId, meta);
            }
        }
        return null;
    }

    /**
     * 同步版：恢复 agent 执行，返回最终回复（无状态架构：无事件扇出，调用方直接消费结果）。
     *
     * <p><b>Turn 租约</b>：与 {@code confirm-stream} 一致先抢租约再恢复——多副本部署下
     * 同一会话的并发确认/对话必须互斥。此前本端点无租约保护（confirm-stream 有），
     * 并发确认会真的执行两次工具；租约在 DB（跨 Pod 生效）。
     *
     * <p>抢不到租约返回 409 {@code turn_in_progress}：语义为"该会话有执行段在进行中"，
     * 调用方可稍后重试（与流式版返回 error 帧的处置差异：HTTP 端点用状态码表达）。
     */
    @PostMapping(value = "/confirm", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> confirm(
            @PathVariable String sessionId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @org.springframework.web.bind.annotation.RequestHeader(required = false)
            org.springframework.http.HttpHeaders requestHeaders,
            @RequestBody ConfirmRequest body) {
        // ★ Windows 路径安全化：与 ChatStreamController 保持一致
        sessionId = io.agentmanager.framework.util.PathSafe.sanitize(sessionId);
        // 归属校验（issue #158）：非归属用户 404（含远程键路由前——确认本身就是写操作）
        if (!io.agentmanager.framework.service.SessionAccessGuard.ownedBy(
                sessionUserStore, sessionId, headerUserId)) {
            return ResponseEntity.status(404).body(Map.of(
                "error", "thread_not_found",
                "message", "Session '" + sessionId + "' not found"));
        }
        if (SessionUserStore.PROTOCOL_AGUI.equals(sessionUserStore.findProtocolBySession(sessionId))) {
            return ResponseEntity.status(409).body(
                new ProtocolMismatchException(sessionId, SessionUserStore.PROTOCOL_AGUI).payload409());
        }

        // MCP 请求级透传头（mcp-chat-header-forward-design §6.5）：confirm 是新的在线请求，
        // 重新捕获、不存历史；远程键路由不经本地恢复，捕获值只作用于本地恢复段
        var forwardHeaders = io.agentmanager.framework.mcp.ChatRequestHeaders.capture(
            requestHeaders, mcpToolRegistrar != null ? mcpToolRegistrar.getForwardHeaderNames() : null);

        // 多行消费路由：显式远程键（task:{task_id}）→ Bridge 调 /resume，不走父 state 恢复、
        // 不抢本会话 turn 租约（唤醒汇总 turn 由 Bridge 自行抢租约驱动）
        if (isRemoteKey(body.confirmKey())) {
            try {
                return ResponseEntity.ok(remoteConfirmBridge.routeDecision(
                    sessionId, normalizeConfirmKey(body.confirmKey()), body.results()));
            } catch (AgentRuntimeService.ConfirmContextNotFoundException e) {
                return ResponseEntity.status(404).body(Map.of(
                    "error", "confirm_context_not_found",
                    "message", "Session not found or confirm context expired"));
            } catch (AgentRuntimeService.ConfirmAlreadyConsumedException e) {
                return ResponseEntity.status(409).body(Map.of(
                    "error", "confirm_already_consumed",
                    "message", "This confirm has already been processed"));
            } catch (Exception e) {
                // resume 失败/endpoint 不可解析等：行已被 CAS 消费，任务保持挂起等待重试
                log.warn("[confirm] remote route failed (sid={}): {}", sessionId, e.getMessage());
                return ResponseEntity.status(500).body(Map.of(
                    "error", "remote_route_failed",
                    "message", String.valueOf(e.getMessage())));
            }
        }

        // 恢复确认时刷新会话-用户映射（确认恢复可能是新的入口，确保映射存在）
        var userId = sessionUserStore.findUserIdBySession(sessionId);
        if (userId != null) {
            sessionUserStore.upsert(sessionId, userId);
        }

        // 抢 Turn 租约：与 confirm-stream / chat 同一把锁（turn_lease 表，跨副本互斥）。
        // 未抢到说明该会话正有执行段在跑（另一副本的对话/确认，或本会话上一段未释放），
        // 此时不得恢复执行——否则两个执行段会同时写同一份 AgentState。
        // 带超时排队：桥接 ask 段收尾窗口（见 ACQUIRE_WAIT），超时回落 409。
        var token = turnLeaseStore.acquire(sessionId, ACQUIRE_WAIT);
        if (token == null) {
            log.info("[confirm] turn_in_progress, rejected (sid={})", sessionId);
            return ResponseEntity.status(409).body(Map.of(
                "error", "turn_in_progress",
                "message", "Session '" + sessionId + "' has an active turn"));
        }
        var lease = new TurnLeaseGuard(turnLeaseStore, sessionId, token);

        try {
            var turnConnectors = runtimeService.pendingTurnConnectors(sessionId);
            List<ConnectorMaterial> turnMaterials = List.of();
            if (turnConnectors != null && !turnConnectors.isEmpty()) {
                turnMaterials = resolveConnectorMaterials(turnConnectors);
                registerConnectors(sessionId, turnMaterials);
            }
            var effectiveForwardHeaders = mergeForwardHeaders(forwardHeaders, requestHeaders, turnMaterials);
            var result = runtimeService.resumeWithConfirm(sessionId, null, body.results(), effectiveForwardHeaders);
            return ResponseEntity.ok(result);
        } catch (ConnectorException e) {
            return ResponseEntity.status(500).body(Map.of(
                "error", e.code(),
                "message", e.errorMessage()));
        } catch (AgentRuntimeService.ConfirmContextNotFoundException e) {
            return ResponseEntity.status(404).body(Map.of(
                "error", "confirm_context_not_found",
                "message", "Session not found or confirm context expired"));
        } catch (AgentRuntimeService.ConfirmAlreadyConsumedException e) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "confirm_already_consumed",
                "message", "This confirm has already been processed"));
        } finally {
            // 租约必须释放：resumeWithConfirm 是阻塞调用（agent.call().block()），
            // 本轮执行段到此结束；不释放会让该会话被锁至 TTL 过期（默认 60s）
            lease.close();
        }
    }

    /**
     * 流式版：确认后事件流（DURABLE_SSE 架构）。
     *
     * <p>与 ChatStreamController.chat 相同的模式：
     * <ol>
     *   <li>acquire turn 租约</li>
     *   <li>beginTurn — 播种 seq 计数器并确保 EventBus 有输出通道</li>
     *   <li>先订阅 EventBus → SSE（避免与 agent 执行的竞态）</li>
     *   <li>启动 agent 恢复执行 → 事件写入 EventBus</li>
     *   <li>onCancel 仅取消 SSE 订阅，不 dispose agent 管道</li>
     * </ol>
     */
    @PostMapping("/confirm-stream")
    public Flux<ServerSentEvent<String>> confirmStream(
            @PathVariable String sessionId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @org.springframework.web.bind.annotation.RequestHeader(required = false)
            org.springframework.http.HttpHeaders requestHeaders,
            @RequestBody ConfirmRequest body) {
        // ★ Windows 路径安全化：与 ChatStreamController 保持一致
        sessionId = io.agentmanager.framework.util.PathSafe.sanitize(sessionId);
        String finalSessionId = sessionId;

        // 归属校验（issue #158）：非归属用户 404（错误先于任何 SSE 帧写出）。
        // 同 subscribe：必须同步 throw，Flux.error 时 SSE 响应头已提交，实测落 500
        if (!io.agentmanager.framework.service.SessionAccessGuard.ownedBy(
                sessionUserStore, sessionId, headerUserId)) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Session '" + sessionId + "' not found");
        }
        if (SessionUserStore.PROTOCOL_AGUI.equals(sessionUserStore.findProtocolBySession(finalSessionId))) {
            throw new ProtocolMismatchException(finalSessionId, SessionUserStore.PROTOCOL_AGUI);
        }

        // MCP 请求级透传头（mcp-chat-header-forward-design §6.5）：confirm 是新的在线请求，
        // 重新捕获、不存历史；远程键路由不经本地恢复，捕获值只作用于本地恢复段
        var forwardHeaders = io.agentmanager.framework.mcp.ChatRequestHeaders.capture(
            requestHeaders, mcpToolRegistrar != null ? mcpToolRegistrar.getForwardHeaderNames() : null);

        // 多行消费路由：远程键 → Bridge 路由（resume + 异步终态唤醒），本流只回执
        // confirm_routed/done 两帧——后续汇总 turn 事件经 EventBus durable 落库，
        // 当前流尾与离线 /subscribe 均可见（设计 §4 步骤 7）
        if (isRemoteKey(body.confirmKey())) {
            return Flux.<ServerSentEvent<String>>create(sink -> {
                try {
                    var routed = remoteConfirmBridge.routeDecision(
                        finalSessionId, normalizeConfirmKey(body.confirmKey()), body.results());
                    sink.next(ServerSentEvent.<String>builder()
                        .data(AgentEventSseSerializer.payload(routed))
                        .build());
                } catch (Exception e) {
                    log.warn("[confirm-stream] remote route failed (sid={}): {}",
                        finalSessionId, e.getMessage());
                    sink.next(errorSSE(finalSessionId, e.getMessage() != null ? e.getMessage()
                        : e.getClass().getSimpleName()));
                }
                // done 终态帧：前端按 done 归一流终态（与本地恢复段同契约）
                sink.next(ServerSentEvent.<String>builder()
                    .data("{\"type\":\"done\"}")
                    .build());
                sink.complete();
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }

        // 恢复确认时刷新会话-用户映射
        var confirmUserId = sessionUserStore.findUserIdBySession(finalSessionId);
        if (confirmUserId != null) {
            sessionUserStore.upsert(finalSessionId, confirmUserId);
        }
        var forwardedPrefix = io.agentmanager.framework.util.ExternalUrlSupport.normalizePrefix(
            requestHeaders != null ? requestHeaders.getFirst("X-Forwarded-Prefix") : null);

        return Flux.<ServerSentEvent<String>>create(sink -> {
            // ===== 1. 预检查确认可用性 =====
            try {
                runtimeService.checkConfirmAvailable(finalSessionId);
            } catch (Exception e) {
                sink.next(errorSSE(finalSessionId, e.getMessage() != null ? e.getMessage()
                    : e.getClass().getSimpleName()));
                sink.complete();
                return;
            }

            // ===== 2. 抢 Turn 租约（带超时排队，桥接 ask 段收尾窗口；超时回 error 帧）=====
            // 本轮 turn id 提前确定并在抢锁前登记意图：跨副本 stop 在租约到手、首个事件
            // 落库前也能解析 replyId（与 /threads/chat 同构，消除 409 turn_not_ready 窗口）。
            String replyId = UUID.randomUUID().toString();
            if (turnIntentStore != null) {
                turnIntentStore.register(finalSessionId, replyId, ChatStreamController.TURN_INTENT_TTL);
            }
            var token = turnLeaseStore.acquire(finalSessionId, ACQUIRE_WAIT);
            if (token == null) {
                clearTurnIntent(finalSessionId, replyId);
                sink.next(errorSSE(finalSessionId, "turn_in_progress: session '" + finalSessionId
                    + "' has an active turn"));
                sink.complete();
                return;
            }
            TurnLeaseGuard lease = new TurnLeaseGuard(turnLeaseStore, finalSessionId, token);

            // ===== 2.5 沙箱生命周期 turn 重注册（§4.4 confirm 恢复）：清除挂起保留窗、
            // 恢复期间续期继续；终态注销挂 endTurn（T2）=====
            if (sandboxLifecycle != null) {
                sandboxLifecycle.onTurnStart(finalSessionId);
            }

            // ===== 2.6 登记停止监视（与 /threads/chat 对齐）=====
            // 进入执行段后属主副本的全局轮询按 replyId 命中本 turn 时调用 SDK interrupt；
            // 收尾（endTurnAndLifecycle/回滚）统一注销并清理本轮意图行。
            if (turnStopWatcher != null
                    && (turnStopSettings == null || turnStopSettings.enabled())) {
                turnStopWatcher.register(finalSessionId, replyId);
            }

            // ===== 3. 准备 EventBus Sinks =====
            // 工具摘要累积器（turn 级）：HITL 批准后的恢复执行段同样要输出「执行 …」人可读摘要，
            // 否则用户批准后看到的又是「🔧 execute 完成」
            var toolSummary = new TurnToolSummaryTracker(finalSessionId, replyId,
                (type, payload) -> eventBus.emitSynthetic(finalSessionId, replyId, type, payload),
                mcpToolRegistrar::displayNameFor);
            // 本轮模型用量累积器（chat-trace-observability-design §2.3/§2.5）：恢复段与对话段
            // 同口径，恢复段 AGENT_END 帧携带本段汇总。turn 闭包局部对象，随 turn 丢弃。
            var usage = new io.agentmanager.framework.service.TurnUsageTracker();
            // 直返完成信号兜底（issue #492，与 ChatStreamController 同契约）：HITL 批准后
            // 恢复段的直返短路同样要发 TEXT_BLOCK_DELTA 信号
            var directReturnSignal = new io.agentmanager.framework.service.DirectReturnSignalTracker(
                mcpToolRegistrar::resolveToolCallMeta,
                (type, payload) -> eventBus.emitSynthetic(finalSessionId, replyId, type, payload));
            // 直返多块文本分隔（issue #494，与 ChatStreamController 同契约）：恢复段直返
            // delta 按 /history 换行拼接口径重写。turn 闭包局部对象，随 turn 丢弃。
            var directReturnJoiner = new io.agentmanager.framework.service.DirectReturnDeltaJoiner();
            var stageProgress = (stageProgressConfig == null || stageProgressConfig.enabled())
                ? new io.agentmanager.framework.service.StageProgressTracker(
                    finalSessionId, replyId,
                    (type, payload) -> eventBus.emitSynthetic(finalSessionId, replyId, type, payload),
                    mcpToolRegistrar::displayNameFor)
                : null;
            // 为何本 turn 只收尾一次（同 ChatStreamController，迟到的回调不得重复 closeSession/release）：
            // 见 TurnFinalizer#endTurn 的教训注释
            var turnEnded = new java.util.concurrent.atomic.AtomicBoolean(false);
            lease.setOnForceRelease(() -> {
                if (lease.tryMarkLostNotified()) {
                    sink.next(TurnFinalizer.interruptedSSE(finalSessionId, "max_lifetime_exceeded"));
                }
                endTurnAndLifecycle(eventBus, lease, finalSessionId, replyId, turnEnded);
            });
            // 沙箱换代提示（§4.4 T4）：confirm 恢复段保留窗过期后被改绑 → 归属校验拦截降级重建
            // → 首个事件前一次性提示「沙箱已重建，未保存的工作区文件可能丢失」
            var turnStartedAt = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
            var sandboxRebuildNotified = new java.util.concurrent.atomic.AtomicBoolean(false);

            // 恢复流事件里的再次挂起同样继承原轮 skills 白名单（issue #264）：先读未消费行
            // （或最近已消费行）再交给 resume 消费，避免第二层确认丢失能力边界
            var turnSkills = runtimeService.pendingTurnSkills(finalSessionId);
            var turnSystemPrompt = runtimeService.pendingTurnSystemPrompt(finalSessionId);
            var turnOutputSchema = runtimeService.pendingTurnOutputSchema(finalSessionId);
            var turnConnectors = runtimeService.pendingTurnConnectors(finalSessionId);

            // 恢复流的**构建**是同步的，且会因用户输入抛异常（未知 tool_call_id →
            // IllegalArgumentException；上下文已被并发消费 → ConfirmContextNotFound）。
            // 回滚为何必须做（续租线程会令 session 永久锁死）：见 TurnFinalizer#abortSetup
            Flux<io.agentscope.core.event.AgentEvent> resumeFlux;
            try {
                List<ConnectorMaterial> turnMaterials = List.of();
                if (turnConnectors != null && !turnConnectors.isEmpty()) {
                    turnMaterials = resolveConnectorMaterials(turnConnectors);
                    registerConnectors(finalSessionId, turnMaterials);
                }
                var effectiveForwardHeaders = mergeForwardHeaders(forwardHeaders, requestHeaders, turnMaterials);
                eventBus.beginTurn(finalSessionId);
                // 冷流：此处只做上下文消费与消息构建，尚未开始执行；透传头随恢复上下文进 RuntimeContext
                resumeFlux = runtimeService.resumeWithConfirmEvents(
                    finalSessionId, null, body.results(), effectiveForwardHeaders, replyId);
            } catch (Exception e) {
                log.warn("confirm-stream setup failed, rolling back (sid={}): {}",
                    finalSessionId, e.getMessage());
                // 沙箱生命周期 turn 注销：onTurnStart（confirm 恢复重注册）已在本段落位，
                // 回滚同样必须注销，防 activeTurns 条目泄漏持续续期（§4.4 T2 终态必注销）
                if (sandboxLifecycle != null) {
                    sandboxLifecycle.onTurnEnd(finalSessionId);
                }
                TurnFinalizer.abortSetup(eventBus, lease, sink, finalSessionId,
                    errorSSE(finalSessionId, e.getMessage() != null ? e.getMessage()
                        : e.getClass().getSimpleName()));
                // 回滚同时注销停止监视并清理本轮意图（本路径不走 endTurnAndLifecycle）
                if (turnStopWatcher != null) {
                    turnStopWatcher.unregister(finalSessionId, replyId);
                }
                clearTurnIntent(finalSessionId, replyId);
                return;
            }

            // ===== 4. 先订阅 EventBus → SSE =====
            var busSub = eventBus.subscribe(finalSessionId, 0, replyId)
                .subscribe(
                    sse -> sink.next(sse),
                    e -> {
                        log.warn("EventBus subscription error on confirm-stream (sid={}): {}",
                            finalSessionId, e.getMessage());
                        sink.error(e);
                    },
                    () -> sink.complete());

            var toolNames = new java.util.concurrent.ConcurrentHashMap<String, String>();
            var toolResultBuffers = new java.util.concurrent.ConcurrentHashMap<String, StringBuilder>();
            var emittedFileIds = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();

            resumeFlux
                .subscribe(
                    event -> handleEventAndEmit(event, finalSessionId, replyId, confirmUserId, lease, sink,
                        turnEnded, turnStartedAt, sandboxRebuildNotified, toolSummary, turnSkills,
                        turnSystemPrompt, turnConnectors, turnOutputSchema, usage, directReturnSignal, directReturnJoiner, stageProgress,
                        forwardedPrefix, toolNames, toolResultBuffers, emittedFileIds),
                    e -> {
                        log.warn("confirm-stream agent error (sid={}): {}",
                            finalSessionId, e.getMessage());
                        if (!lease.isLost()) {
                            // 丢锁后这场 error 多半是丢锁的后果，再落一条只会占用新 owner 的 seq
                            var errText = e.getMessage() != null
                                ? e.getMessage() : e.getClass().getSimpleName();
                            eventBus.emitSynthetic(finalSessionId, replyId, "error",
                                "{\"type\":\"error\",\"error\":" + AgentEventSseSerializer.jsonEsc(errText) + "}");
                            // 失败留痕：刷新后 history 可见「本次执行失败：…」（否则只剩孤儿提问）
                            if (sessionMessageStore != null) {
                                try {
                                    var text = io.agentmanager.framework.service.StateDataParser
                                        .maskSensitiveTextBounded(errText, 500);
                                    sessionMessageStore.archiveTurnError(finalSessionId, replyId,
                                        "⚠️ 本次执行失败：" + text);
                                } catch (Exception ex) {
                                    log.debug("record confirm turn error failed (sid={}): {}",
                                        finalSessionId, ex.getMessage());
                                }
                            }
                        }
                        endTurnAndLifecycle(eventBus, lease, finalSessionId, replyId, turnEnded);
                    },
                    // 正常完成：幂等兜底（AGENT_END 已在 handleEventAndEmit 中收尾）
                    () -> endTurnAndLifecycle(eventBus, lease, finalSessionId, replyId, turnEnded));

            // ===== 6. onCancel：仅取消 SSE 订阅，不 dispose agent 管道 =====
            sink.onCancel(() -> {
                log.info("SSE disconnected, agent execution continues on confirm-stream (sid={}, rid={})",
                    finalSessionId, replyId);
                busSub.dispose();
            });

        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    // ===== 事件处理（写入 EventBus） =====

    private List<ConnectorMaterial> resolveConnectorMaterials(List<ConnectorSpec> specs) {
        if (dynamicConnectorService == null) {
            throw new ConnectorException("connector_registry_disabled", "连接器注册中心未启用");
        }
        return dynamicConnectorService.resolve(specs);
    }

    private void registerConnectors(String sessionId, List<ConnectorMaterial> materials) {
        if (materials == null || materials.isEmpty()) {
            return;
        }
        if (dynamicConnectorService == null) {
            throw new ConnectorException("connector_registry_disabled", "连接器注册中心未启用");
        }
        dynamicConnectorService.ensureRegistered(runtimeService.getAgent(sessionId), materials);
    }

    private io.agentmanager.framework.mcp.ChatRequestHeaders mergeForwardHeaders(
            io.agentmanager.framework.mcp.ChatRequestHeaders base,
            org.springframework.http.HttpHeaders requestHeaders,
            List<ConnectorMaterial> materials) {
        if (materials == null || materials.isEmpty() || dynamicConnectorService == null) {
            return base;
        }
        var extra = io.agentmanager.framework.mcp.ChatRequestHeaders.capture(
            requestHeaders, dynamicConnectorService.forwardHeaderNames(materials));
        if (extra.headers().isEmpty()) {
            return base;
        }
        var merged = new java.util.LinkedHashMap<String, String>(base.headers());
        merged.putAll(extra.headers());
        return new io.agentmanager.framework.mcp.ChatRequestHeaders(Map.copyOf(merged));
    }

    /** 单帧处理：HITL 落库 + 事件写入 EventBus + 终态关闭 */
    private void handleEventAndEmit(io.agentscope.core.event.AgentEvent event,
                                    String sessionId, String replyId, String userId, TurnLeaseGuard lease,
                                    reactor.core.publisher.FluxSink<ServerSentEvent<String>> sink,
                                    java.util.concurrent.atomic.AtomicBoolean turnEnded,
                                    java.util.concurrent.atomic.AtomicLong turnStartedAt,
                                    java.util.concurrent.atomic.AtomicBoolean sandboxRebuildNotified,
                                    TurnToolSummaryTracker toolSummary,
                                    java.util.List<String> turnSkills,
                                    String turnSystemPrompt,
                                    java.util.List<ConnectorSpec> turnConnectors,
                                    String turnOutputSchema,
                                    io.agentmanager.framework.service.TurnUsageTracker usage,
                                    io.agentmanager.framework.service.DirectReturnSignalTracker directReturnSignal,
                                    io.agentmanager.framework.service.DirectReturnDeltaJoiner directReturnJoiner,
                                    io.agentmanager.framework.service.StageProgressTracker stageProgress,
                                    String forwardedPrefix,
                                    java.util.concurrent.ConcurrentHashMap<String, String> toolNames,
                                    java.util.concurrent.ConcurrentHashMap<String, StringBuilder> toolResultBuffers,
                                    java.util.Set<String> emittedFileIds) {
        // 为何丢租约必须立刻停写、终态帧为何不落库：见 TurnFinalizer#stopIfLeaseLost
        if (TurnFinalizer.stopIfLeaseLost(eventBus, lease, sessionId, sink, "[confirm]")) {
            if (turnStopWatcher != null) {
                turnStopWatcher.unregister(sessionId, replyId);
            }
            clearTurnIntent(sessionId, replyId);
            return;
        }

        // 直返多块文本分隔（issue #494）：先于一切消费方重写，SSE/落库/回放同帧一致
        event = directReturnJoiner.apply(event);
        if (stageProgress != null) {
            if (turnStopWatcher != null && turnStopWatcher.isStopRequested(replyId)) {
                stageProgress.markStopped();
            }
            event = stageProgress.process(event);
            if (event == null) {
                return;
            }
        }

        // 直返完成信号跟踪（issue #492，同 ChatStreamController）
        directReturnSignal.onEvent(event);

        // 沙箱换代提示帧（§4.4 T4 恢复路径，同 ChatStreamController）：归属失效降级重建后
        // 在首个事件前一次性提示，前端据此展示「未保存的工作区文件可能丢失」
        if (!sandboxRebuildNotified.get() && sandboxLifecycle != null
                && sandboxLifecycle.popSandboxRebuiltSince(sessionId, turnStartedAt.get())) {
            sandboxRebuildNotified.set(true);
            eventBus.emitSynthetic(sessionId, replyId, "sandbox_rebuilt",
                "{\"type\":\"sandbox_rebuilt\",\"message\":\"沙箱已重建，未保存的工作区文件可能丢失\"}");
        }

        boolean stopRequested = turnStopWatcher != null
            && turnStopWatcher.isStopRequested(replyId);
        if (stopRequested
                && event instanceof io.agentscope.core.event.AgentResultEvent resultEvent
                && resultEvent.getResult() != null
                && resultEvent.getResult().getGenerateReason()
                    == io.agentscope.core.message.GenerateReason.INTERRUPTED) {
            log.info("[confirm] suppress SDK interrupt recovery message (sid={}, rid={})",
                sessionId, replyId);
            return;
        }

        if (event instanceof io.agentscope.core.event.ToolCallStartEvent start) {
            if (start.getToolCallId() != null && start.getToolCallName() != null) {
                toolNames.put(start.getToolCallId(), start.getToolCallName());
            }
            toolSummary.onToolCallStart(start);
        } else if (event instanceof io.agentscope.core.event.ToolCallDeltaEvent d) {
            toolSummary.onToolCallDelta(d);
        } else if (event instanceof io.agentscope.core.event.ToolResultTextDeltaEvent r) {
            toolSummary.onToolResultDelta(r);
            if (r.getToolCallId() != null && !AgentEventSseSerializer.isRemoteForwarded(event)) {
                var tName = toolNames.getOrDefault(r.getToolCallId(), r.getToolCallName());
                boolean explicit = "present_file".equals(tName) || "present_files".equals(tName) || "present_url".equals(tName);
                if (explicit || (fileDeliveryService != null && fileDeliveryService.hasExternalUrlAllowlist())) {
                    var buf = toolResultBuffers.computeIfAbsent(r.getToolCallId(), k -> new StringBuilder());
                    synchronized (buf) {
                        var delta = String.valueOf(r.getDelta());
                        int room = TOOL_RESULT_BUFFER_MAX - buf.length();
                        if (room > 0) {
                            buf.append(delta.length() > room ? delta.substring(0, room) : delta);
                        }
                    }
                }
            }
        }

        // 本轮模型用量累积（chat-trace-observability-design §2.3）
        if (event instanceof io.agentscope.core.event.ModelCallEndEvent mce) {
            usage.onModelCallEnd(mce);
        }

        if (event instanceof io.agentscope.core.event.RequireUserConfirmEvent) {
            if (turnConnectors != null && !turnConnectors.isEmpty()) {
                runtimeService.storeConfirmContext(sessionId, event, turnSkills, turnSystemPrompt,
                    turnOutputSchema, turnConnectors);
            } else if (turnOutputSchema != null && !turnOutputSchema.isBlank()) {
                runtimeService.storeConfirmContext(sessionId, event, turnSkills, turnSystemPrompt, turnOutputSchema);
            } else {
                runtimeService.storeConfirmContext(sessionId, event, turnSkills, turnSystemPrompt);
            }
            if (sandboxLifecycle != null) {
                sandboxLifecycle.onConfirmHold(sessionId);
            }
        }

        if (event.getType() == io.agentscope.core.event.AgentEventType.AGENT_END
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            if (stopRequested) {
                eventBus.emitSynthetic(sessionId, replyId, "cancelled",
                    "{\"type\":\"cancelled\",\"reason\":\"user_stopped\"}");
            } else if (sandboxOutputAutoPresenter != null
                    && fileDeliveryService != null
                    && runtimeService.findPendingConfirm(sessionId) == null) {
                for (var asset : sandboxOutputAutoPresenter.collectUnpresentedOutputs(sessionId, userId)) {
                    if (emittedFileIds.add(asset.id())) {
                        eventBus.emitSynthetic(sessionId, replyId, "file_ready",
                            AgentEventSseSerializer.payload(
                                fileDeliveryService.buildFileReadyPayload(asset, forwardedPrefix)));
                        fileDeliveryService.bindToSessionIfUnowned(asset, sessionId, replyId);
                    }
                }
            }
        }

        // ★ 核心变化：事件写入 EventBus（而非直接写入 FluxSink）；
        // TOOL_CALL_START 命中 MCP App ui 映射时携带 ui 元数据（与 ChatStreamController 同一契约，
        // 恢复执行流里再调 UI 工具时卡片才能照常渲染）
        String payloadOverride = event.getType() == io.agentscope.core.event.AgentEventType.AGENT_END
                && !AgentEventSseSerializer.isRemoteForwarded(event)
            ? agentEndPayload(event, sessionId, usage, turnStartedAt.get())
            : payloadForEvent(event, sessionId);
        eventBus.emit(sessionId, event, replyId, payloadOverride);
        if (turnOutputSchema != null && !turnOutputSchema.isBlank()
                && event instanceof io.agentscope.core.event.AgentResultEvent resultEvent
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            var structuredData = StructuredEventBridge.extractStructuredData(resultEvent.getResult());
            if (structuredData != null) {
                eventBus.emitSynthetic(sessionId, replyId, "structured_output",
                    StructuredEventBridge.structuredOutputPayload(sessionId, structuredData));
            }
        }

        // ★ 工具摘要帧（与 ChatStreamController 同一契约）：HITL 恢复段的工具调用同样要
        // 展示「执行 …」而非「🔧 execute 完成」
        try {
            if (event instanceof io.agentscope.core.event.ToolCallEndEvent e) {
                toolSummary.onToolCallEnd(e);
            } else if (event instanceof io.agentscope.core.event.ToolResultEndEvent e) {
                toolSummary.onToolResultEnd(e);
            }
        } catch (Exception e) {
            log.debug("tool summary synthesis failed (sid={}): {}", sessionId, e.getMessage());
        }

        if (event instanceof io.agentscope.core.event.ToolResultEndEvent tre
                && tre.getToolCallId() != null
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            var buf = toolResultBuffers.remove(tre.getToolCallId());
            if (buf != null && (tre.getState() == null
                    || tre.getState() == io.agentscope.core.message.ToolResultState.SUCCESS)) {
                String raw;
                synchronized (buf) { raw = buf.toString(); }
                var tName = toolNames.getOrDefault(tre.getToolCallId(), tre.getToolCallName());
                if ("present_file".equals(tName) || "present_files".equals(tName) || "present_url".equals(tName)) {
                    emitConfirmExplicitFileReady(sessionId, replyId, raw, forwardedPrefix, emittedFileIds);
                } else if (fileDeliveryService != null && fileDeliveryService.hasExternalUrlAllowlist()) {
                    for (var asset : fileDeliveryService.captureExternalUrls(userId, raw)) {
                        if (emittedFileIds.add(asset.id())) {
                            eventBus.emitSynthetic(sessionId, replyId, "file_ready",
                                AgentEventSseSerializer.payload(
                                    fileDeliveryService.buildFileReadyPayload(asset, forwardedPrefix)));
                            fileDeliveryService.bindToSessionIfUnowned(asset, sessionId, replyId);
                        }
                    }
                }
            }
        }

        if (event.getType() == io.agentscope.core.event.AgentEventType.AGENT_END
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            endTurnAndLifecycle(eventBus, lease, sessionId, replyId, turnEnded);
        }
    }

    private String agentEndPayload(io.agentscope.core.event.AgentEvent event, String sessionId,
                                   io.agentmanager.framework.service.TurnUsageTracker usage,
                                   long turnStartedAtMs) {
        var usagePayload = new LinkedHashMap<String, Object>();
        usagePayload.put("input_tokens", usage.inputTokens());
        usagePayload.put("cached_tokens", usage.cachedTokens());
        usagePayload.put("output_tokens", usage.outputTokens());
        usagePayload.put("total_tokens", usage.totalTokens());
        usagePayload.put("model_calls", usage.modelCalls());
        var payload = new LinkedHashMap<String, Object>();
        payload.put("type", event.getType().name());
        payload.put("id", event.getId());
        payload.put("session_id", sessionId);
        payload.put("usage", usagePayload);
        payload.put("elapsed_ms", Math.max(0, System.currentTimeMillis() - turnStartedAtMs));
        return AgentEventSseSerializer.payload(payload);
    }

    /**
     * turn 收尾 + 沙箱生命周期终态注销（§4.4 T2）：endTurn CAS 首胜才注销——注销只挂 turn
     * 终态（错误回调/正常完成/AGENT_END 三入口经此汇聚），不挂 per-call stop()。
     * 首胜同时注销停止监视并清理本轮意图行（confirm 恢复段在租约到手前登记意图）。
     */
    private void emitConfirmExplicitFileReady(String sessionId, String replyId, String raw,
                                              String forwardedPrefix, java.util.Set<String> emittedFileIds) {
        try {
            var node = FILE_JSON.readTree(raw);
            if (node != null && node.isTextual()) {
                node = FILE_JSON.readTree(node.asText());
            }
            if (node == null || !node.isObject() || node.has("error")) {
                return;
            }
            if (node.has("files") && node.get("files").isArray()) {
                for (var item : node.get("files")) {
                    emitConfirmSingleNode(item, sessionId, replyId, forwardedPrefix, emittedFileIds);
                }
                return;
            }
            emitConfirmSingleNode(node, sessionId, replyId, forwardedPrefix, emittedFileIds);
        } catch (Exception e) {
            log.warn("[confirm] file_ready synthesis failed: {}", e.getMessage());
        }
    }

    private void emitConfirmSingleNode(com.fasterxml.jackson.databind.JsonNode node,
                                       String sessionId, String replyId,
                                       String forwardedPrefix, java.util.Set<String> emittedFileIds) {
        if (node == null || !node.has("file_id")) {
            return;
        }
        var fileId = node.get("file_id").asText();
        var fileName = node.has("file_name") && !node.get("file_name").isNull()
            ? node.get("file_name").asText() : "file";
        var mimeType = node.has("mime_type") && !node.get("mime_type").isNull()
            ? node.get("mime_type").asText() : null;
        long size = node.has("size") ? node.get("size").asLong() : 0;
        var existing = fileAssetStore != null ? fileAssetStore.get(fileId) : java.util.Optional.<io.agentmanager.framework.service.FileAssetStore.FileAsset>empty();
        if (existing != null && existing.isPresent() && fileDeliveryService != null) {
            var resolved = fileDeliveryService.resolveDelivery(existing.get(), sessionId, replyId, false);
            if (resolved != null) {
                fileId = resolved.id();
                fileName = resolved.fileName();
                mimeType = resolved.mimeType();
                size = resolved.size();
            }
            if (sandboxOutputAutoPresenter != null && resolved != null) {
                sandboxOutputAutoPresenter.markPresented(sessionId, resolved.workspacePath());
            }
        } else if (fileAssetStore != null) {
            fileAssetStore.updateReplyId(fileId, replyId);
            fileAssetStore.updateSessionId(fileId, sessionId);
        }
        if (!emittedFileIds.add(fileId)) {
            return;
        }
        var payload = fileDeliveryService != null
            ? fileDeliveryService.buildFileReadyPayload(fileId, fileName, mimeType, size, forwardedPrefix)
            : new LinkedHashMap<String, Object>(java.util.Map.of(
                "type", "file_ready", "file_id", fileId, "file_name", fileName,
                "size", size, "download_url", (forwardedPrefix == null ? "" : forwardedPrefix) + "/files/" + fileId));
        eventBus.emitSynthetic(sessionId, replyId, "file_ready", AgentEventSseSerializer.payload(payload));
    }



    private void endTurnAndLifecycle(SessionEventBus eventBus, TurnLeaseGuard lease,
                                     String sessionId, String replyId,
                                     java.util.concurrent.atomic.AtomicBoolean turnEnded) {
        TurnFinalizer.endTurn(eventBus, lease, sessionId, turnEnded, () -> {
            if (turnStopWatcher != null) {
                turnStopWatcher.unregister(sessionId, replyId);
            }
            clearTurnIntent(sessionId, replyId);
            if (sandboxLifecycle != null) {
                sandboxLifecycle.onTurnEnd(sessionId);
            }
            if (sandboxOutputAutoPresenter != null && runtimeService.findPendingConfirm(sessionId) == null) {
                sandboxOutputAutoPresenter.clearTurn(sessionId);
            }
        });
    }

    /** 清理本轮意图行（replyId 栅栏；store 不可用时 no-op，TTL 兜底）。 */
    private void clearTurnIntent(String sessionId, String replyId) {
        if (turnIntentStore != null) {
            turnIntentStore.clear(sessionId, replyId);
        }
    }

    /** 错误帧：走 payload(Map.of(...))，键序受 JDK SALT 影响非确定——帧构造留在本控制器、
     *  不收口进 TurnFinalizer（两侧工厂字节不等价，见 TurnFinalizer#abortSetup javadoc）；
     *  带会话归属（chat-trace-observability-design §3.2） */
    private static ServerSentEvent<String> errorSSE(String sessionId, String msg) {
        return ServerSentEvent.<String>builder()
            .data(AgentEventSseSerializer.payload(Map.of(
                "type", "error", "error", msg, "session_id", sessionId)))
            .build();
    }

    /** 请求体：results 必带；confirmKey 可选（缺省 'local'——本地行现状语义；'task:{task_id}' 走远程路由） */
    public record ConfirmRequest(List<Map<String, Object>> results, String confirmKey) {
        /** 兼容构造：无 confirmKey（本地行，现状语义） */
        public ConfirmRequest(List<Map<String, Object>> results) {
            this(results, null);
        }
    }
}
