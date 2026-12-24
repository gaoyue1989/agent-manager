package io.agentmanager.framework.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.SandboxConfig;
import io.agentmanager.framework.connector.ConnectorDefinition;
import io.agentmanager.framework.connector.ConnectorMaterial;
import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentmanager.framework.connector.DynamicConnectorService;
import io.agentmanager.framework.service.ConnectorToolFilterMiddleware;
import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.ModelCatalog;
import io.agentmanager.framework.service.PresetAnswerMiddleware.PresetAnswer;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionEventStore;
import io.agentmanager.framework.service.SessionTitleService;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentmanager.framework.service.UiContextStore;
import io.agentmanager.framework.service.UploadWorkspaceInjector;
import io.agentmanager.framework.service.WorkspaceReader;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 对话入口端点测试（{@code POST /threads/chat}，sessionId 在请求体中，可选）。
 *
 * <p>核心验证：
 * <ul>
 *   <li>事件经 EventBus 广播而非直吐 FluxSink</li>
 *   <li>onCancel 不 dispose agent 管道</li>
 *   <li>sessionId 省略时自动生成 UUID 并首发 session_created</li>
 *   <li>write_file → KV 同步、工具审计等副作用</li>
 * </ul>
 *
 * <p>注意：sessionId 不能包含 Windows 路径非法字符（如 :），
 * 因为 Controller 内部会调用 PathSafe.sanitize 把 : 替换为 _，
 * 导致 Mockito 精确匹配参数失败。这里统一用 - 代替 :。
 */
class ChatStreamControllerTest {

    private static final Pattern SESSION_ID_FIELD =
        Pattern.compile("\"session_id\":\"([^\"]+)\"");

    private ChatStreamController controller;
    private ChatUiChannel chatChannel;
    private AgentRuntimeService runtimeService;
    private TurnLeaseStore turnLeaseStore;
    private UploadWorkspaceInjector workspaceInjector;
    private SandboxConfig sandboxConfig;
    private SandboxRuntime sandboxRuntime;
    private SessionEventBus eventBus;
    private SessionEventStore eventStore;
    private SessionUserStore sessionUserStore;
    private WorkspaceReader workspaceReader;
    private AgentManagerProperties props;
    private McpToolRegistrar mcpToolRegistrar;
    private ModelCatalog modelCatalog;
    private SessionTitleService sessionTitleService;

    @BeforeEach
    void setUp() {
        chatChannel = mock(ChatUiChannel.class);
        runtimeService = mock(AgentRuntimeService.class);
        turnLeaseStore = mock(TurnLeaseStore.class);
        workspaceInjector = mock(UploadWorkspaceInjector.class);
        sandboxConfig = mock(SandboxConfig.class);
        // forced=false = 默认非沙箱档（对齐原 when(sandboxConfig.enabled()).thenReturn(false) 语义）
        sandboxRuntime = new SandboxRuntime(sandboxConfig, false);
        eventStore = mock(SessionEventStore.class);
        workspaceReader = mock(WorkspaceReader.class);
        props = mock(AgentManagerProperties.class);
        sessionUserStore = mock(SessionUserStore.class);
        mcpToolRegistrar = mock(McpToolRegistrar.class);
        modelCatalog = mock(ModelCatalog.class);
        sessionTitleService = mock(SessionTitleService.class);
        eventBus = new SessionEventBus(eventStore,
            Duration.ofMillis(100), Duration.ofMinutes(5), 64);

        // 默认间隔；个别用例会重新打桩成亚秒值来逼出丢锁，故 lenient
        lenient().when(turnLeaseStore.renewInterval()).thenReturn(Duration.ofSeconds(20));
        // dispatchStream(InboundMessage) 路径要求 channelId 非空（InboundMessage 构造校验），
        // mock channel 默认返回 null——打桩为 ChatUiChannel 的 CHANNEL_ID 语义值
        lenient().when(chatChannel.channelId()).thenReturn("chatui");
        // TurnLeaseGuard 构造时就要算「到必须停手」的时长，ttl() 缺了会 NPE
        lenient().when(turnLeaseStore.ttl()).thenReturn(Duration.ofSeconds(60));
        when(props.file()).thenReturn(FileControllerTest.testProps().file());
        when(runtimeService.findPendingConfirm(anyString())).thenReturn(null);
        when(workspaceInjector.buildContentBlocks(any(), any(), any())).thenAnswer(inv -> {
            var msg = (String) inv.getArgument(1);
            var blocks = new ArrayList<io.agentscope.core.message.ContentBlock>();
            if (msg != null && !msg.isBlank()) {
                blocks.add(io.agentscope.core.message.TextBlock.builder().text(msg).build());
            }
            return blocks;
        });
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        when(eventStore.findMaxSeq(anyString())).thenReturn(0);
        when(eventStore.findLatest(anyString())).thenReturn(null);
        when(eventStore.queryAfter(anyString(), anyString(), anyInt())).thenReturn(Flux.empty());
        when(turnLeaseStore.isHeld(anyString())).thenReturn(false);

        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        controller = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, eventBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);
    }

    /** 等续租线程跑过头一拍（存根返回 LOST → guard 随即置位丢锁） */
    private void awaitRenewCalled() {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            boolean called = mockingDetails(turnLeaseStore).getInvocations().stream()
                .anyMatch(i -> "renew".equals(i.getMethod().getName()));
            if (called) {
                return;
            }
            sleep(5);
        }
        fail("续租线程未在 3s 内被调用");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<String> collect(String sessionId, String message, String userId) {
        return collect(sessionId, message, userId, null);
    }

    private List<String> collect(String sessionId, String message, String userId, List<String> fileIds) {
        return collect(sessionId, message, userId, fileIds, null);
    }

    private List<String> collect(String sessionId, String message, String userId, List<String> fileIds,
                                 String systemPrompt) {
        var frames = controller.chat(
                new ChatStreamController.ChatRequest(message, userId, sessionId, fileIds, null, null, null,
                    null, systemPrompt), null, null, null)
            .collectList().block(Duration.ofSeconds(10));
        return frames == null ? List.of() : frames.stream().map(f -> f.data()).toList();
    }

    @Test
    void agentEndShouldCarryTurnUsageSummary() {
        var sessionId = "test-user-usage";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        var start = new io.agentscope.core.event.AgentStartEvent(sessionId, "reply-u1", "assistant");
        var callEnd1 = new io.agentscope.core.event.ModelCallEndEvent("reply-u1",
            new io.agentscope.core.model.ChatUsage(100, 10, 60, 0.0));
        var callEnd2 = new io.agentscope.core.event.ModelCallEndEvent("reply-u1",
            new io.agentscope.core.model.ChatUsage(200, 20, 150, 0.0));
        var end = new AgentEndEvent("reply-u1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start, (AgentEvent) callEnd1,
                (AgentEvent) callEnd2, (AgentEvent) end));

        var frames = collect(sessionId, "hello", "alice");
        var last = frames.get(frames.size() - 1);
        assertTrue(last.contains("\"type\":\"AGENT_END\""), "AGENT_END 应为最后一帧: " + frames);
        assertTrue(last.contains("\"usage\":{\"input_tokens\":300"), "两次模型调用求和: " + last);
        assertTrue(last.contains("\"cached_tokens\":210"), last);
        assertTrue(last.contains("\"output_tokens\":30"), last);
        assertTrue(last.contains("\"total_tokens\":330"), last);
        assertTrue(last.contains("\"model_calls\":2"), last);
        assertTrue(last.contains("\"elapsed_ms\":"), last);
        assertTrue(last.contains("\"session_id\":\"" + sessionId + "\""), last);
    }

    @Test
    void chatFramesShouldCarrySessionIdOnEveryDataFrame() {
        // chat-trace-observability-design §3：经 EventBus 的每一条帧（含 delta 热路径）顶层
        // 恒带 session_id
        var sessionId = "test-user-sid";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        var delta = new TextBlockDeltaEvent("reply-d1", "block-d1", "Hi");
        var end = new AgentEndEvent("reply-d1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) delta, (AgentEvent) end));

        var frames = collect(sessionId, "hello", "alice");
        int dataFrames = 0;
        for (String f : frames) {
            if (f == null) continue;   // EventBus comment 心跳帧 data=null
            dataFrames++;
            assertTrue(f.contains("\"session_id\":\"" + sessionId + "\""),
                "每帧恒带 session_id: " + f);
        }
        assertTrue(dataFrames >= 2, "至少覆盖 delta/AGENT_END 两类帧: " + frames);
    }

    @Test
    void agentStartFrameShouldCarryCreatedAtEpochMillis() {
        // 追加需求④：AGENT_START 帧携带 created_at（agent 开始处理墙钟时刻，毫秒时间戳）
        var sessionId = "test-user-startat";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        var start = new io.agentscope.core.event.AgentStartEvent(sessionId, "reply-st1", "assistant");
        var end = new AgentEndEvent("reply-st1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start, (AgentEvent) end));

        var frames = collect(sessionId, "hello", "alice");
        var startFrame = frames.stream()
            .filter(f -> f != null && f.contains("AGENT_START")).findFirst().orElseThrow();
        assertTrue(startFrame.contains(
            "\"created_at\":" + Instant.parse(start.getCreatedAt()).toEpochMilli()),
            "created_at 应为毫秒时间戳: " + startFrame);
    }

    @Test
    void chatShouldEmitEventsViaEventBus() {
        var sessionId = "test-user-s1";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        var delta = new TextBlockDeltaEvent("reply-1", "block-1", "Hi");
        var end = new AgentEndEvent("reply-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) delta, (AgentEvent) end));

        var frames = collect(sessionId, "hello", "alice");
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("TEXT_BLOCK_DELTA")),
            "应通过 EventBus 输出: " + frames);

        verify(turnLeaseStore).tryAcquire(sessionId);
        // endTurn 先 closeSession 再放锁：流一结束 collect() 就返回了，而 release 还在 boundedElastic 线程上，必须等待
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-1");
    }

    @Test
    void chatShouldCarryForwardHeadersIntoInboundMessage() {
        // mcp-chat-header-forward-design §6.2：配置驱动捕获的透传头随 InboundMessage 的
        // runtimeContext 进 agent turn（typed attribute），denylist 头不捕获
        var sessionId = "test-user-fwd";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        when(mcpToolRegistrar.getForwardHeaderNames()).thenReturn(Set.of("authorization"));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-1")));

        var requestHeaders = new org.springframework.http.HttpHeaders();
        requestHeaders.add("Authorization", "Bearer tok-abc");
        requestHeaders.add("Cookie", "sid=secret");
        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", sessionId, null, null, null, null, null),
                null, null, requestHeaders)
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        var carried = captor.getValue().runtimeContext().get(
            io.agentmanager.framework.mcp.ChatRequestHeaders.class);
        assertNotNull(carried, "声明的透传头应随 InboundMessage 随行");
        assertEquals(Map.of("authorization", "Bearer tok-abc"), carried.headers(),
            "denylist 头（cookie）不得被捕获");
    }

    @Test
    void chatShouldNotCarryHeadersWhenNothingDeclared() {
        // 零声明服务：capture 空集 → runtimeContext 无 ChatRequestHeaders attribute（行为不变）
        var sessionId = "test-user-nofwd";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-1")));

        var requestHeaders = new org.springframework.http.HttpHeaders();
        requestHeaders.add("Authorization", "Bearer tok-abc");
        controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", sessionId, null, null, null, null, null),
                null, null, requestHeaders)
            .collectList().block(Duration.ofSeconds(10));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertNull(captor.getValue().runtimeContext().get(
            io.agentmanager.framework.mcp.ChatRequestHeaders.class));
    }

    private static final String PRESET_QUESTION = "今日头条有哪些？";
    private static final String PRESET_ANSWER = "今天共有三条要闻。";

    private static ChatStreamController.ChatRequest.PresetTurn presetTurn() {
        return new ChatStreamController.ChatRequest.PresetTurn(PRESET_QUESTION, PRESET_ANSWER);
    }

    private static ChatStreamController.ChatRequest presetRequest(String sessionId, String message,
            List<String> fileIds, ChatStreamController.ChatRequest.PresetTurn presetTurn) {
        return new ChatStreamController.ChatRequest(message, "alice", sessionId, fileIds, null, null,
            null, presetTurn);
    }

    private List<String> framesOf(ChatStreamController.ChatRequest request) {
        var frames = controller.chat(request, null, null, null).map(f -> f.data()).collectList()
            .block(Duration.ofSeconds(10));
        return frames == null ? List.of() : frames;
    }

    private void assertPresetTurnRejected(String code, ChatStreamController.ChatRequest request) {
        var frames = framesOf(request);
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"error\"")
                && f.contains(code)), "应返回 " + code + " 的 error 帧: " + frames);
    }

    private void assertNoTurnStarted() {
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
        verify(sessionUserStore, never()).upsert(anyString(), anyString(), anyString());
        verify(turnLeaseStore, never()).tryAcquire(anyString());
        verify(sessionTitleService, never()).generateAsync(any(), any(), any());
    }

    @Test
    void presetTurnShouldCarryTheAnswerAndUseTheQuestionAsTheUserMessage() {
        var sessionId = "test-user-preset";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-preset")));

        var frames = framesOf(presetRequest(sessionId, "  ", List.of(), presetTurn()));

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"AGENT_END\"")),
            "预置轮应照常走完轮次: " + frames);
        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        var inbound = captor.getValue();
        var preset = inbound.runtimeContext().get(PresetAnswer.class);
        assertNotNull(preset, "预置答案应随 InboundMessage 的 runtimeContext 进 agent turn");
        assertEquals(PRESET_ANSWER, preset.text());
        assertEquals(1, inbound.messages().size());
        assertEquals(PRESET_QUESTION, inbound.messages().get(0).getTextContent());
        verify(sessionTitleService).generateAsync(sessionId, PRESET_QUESTION, "alice");
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-1");
    }

    @Test
    void presetTurnOnNewSessionShouldEmitSessionCreatedFirstAndTitleTheSession() {
        when(turnLeaseStore.tryAcquire(anyString())).thenReturn("tok-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-preset")));

        var frames = framesOf(presetRequest(null, null, null, presetTurn()));

        assertFalse(frames.isEmpty(), "预置轮应有帧返回");
        var matcher = SESSION_ID_FIELD.matcher(frames.get(0));
        assertTrue(matcher.find(), "新会话首帧应为 session_created: " + frames);
        verify(sessionTitleService).generateAsync(matcher.group(1), PRESET_QUESTION, "alice");
        verify(sessionUserStore).upsert(matcher.group(1), "alice", SessionUserStore.PROTOCOL_NATIVE);
    }

    @Test
    void presetTurnShouldKeepDeclaredForwardHeadersAlongsideTheAnswer() {
        var sessionId = "test-user-preset-fwd";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        when(mcpToolRegistrar.getForwardHeaderNames()).thenReturn(Set.of("authorization"));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-preset")));
        var requestHeaders = new org.springframework.http.HttpHeaders();
        requestHeaders.add("Authorization", "Bearer tok-abc");

        controller.chat(presetRequest(sessionId, null, null, presetTurn()), null, null, requestHeaders)
            .collectList().block(Duration.ofSeconds(10));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        var runtimeContext = captor.getValue().runtimeContext();
        assertEquals(PRESET_ANSWER, runtimeContext.get(PresetAnswer.class).text());
        assertEquals(Map.of("authorization", "Bearer tok-abc"),
            runtimeContext.get(io.agentmanager.framework.mcp.ChatRequestHeaders.class).headers());
    }

    @Test
    void turnWithoutPresetTurnShouldNotCarryPresetAnswer() {
        var sessionId = "test-user-no-preset";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-1")));

        collect(sessionId, "hello", "alice");

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertNull(captor.getValue().runtimeContext().get(PresetAnswer.class));
    }

    @Test
    void presetTurnWithBlankQuestionOrAnswerShouldBeRejectedBeforeTheTurnStarts() {
        var invalid = List.of(
            new ChatStreamController.ChatRequest.PresetTurn("  ", PRESET_ANSWER),
            new ChatStreamController.ChatRequest.PresetTurn(null, PRESET_ANSWER),
            new ChatStreamController.ChatRequest.PresetTurn(PRESET_QUESTION, ""),
            new ChatStreamController.ChatRequest.PresetTurn(PRESET_QUESTION, " \n"));
        for (var turn : invalid) {
            assertPresetTurnRejected("preset_turn_invalid", presetRequest(null, null, null, turn));
        }

        assertNoTurnStarted();
    }

    @Test
    void presetTurnCombinedWithMessageOrFileIdsShouldBeRejected() {
        assertPresetTurnRejected("preset_turn_conflict", presetRequest(null, "hello", null, presetTurn()));
        assertPresetTurnRejected("preset_turn_conflict",
            presetRequest(null, null, List.of("f-1"), presetTurn()));

        assertNoTurnStarted();
    }

    @Test
    void chatShouldStopWritingAfterLeaseLost() throws Exception {
        // 本副本丢了该 session 的执行权之后，继续 append 会与新 owner 的 seq 区间重叠
        // ——这正是 C1 要防的事。所以后续事件必须被丢弃，且收尾走 abandonTurn（丢弃缓冲）
        // 而不是 finishTurn（刷缓冲）。
        var sessionId = "test-user-lost";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-lost");
        // 亚秒配置把「丢锁」逼到 20ms 内出现
        when(turnLeaseStore.renewInterval()).thenReturn(Duration.ofMillis(20));
        when(turnLeaseStore.ttl()).thenReturn(Duration.ofMillis(60));
        lenient().when(turnLeaseStore.renew(anyString(), anyString()))
            .thenReturn(TurnLeaseStore.RenewOutcome.LOST);

        // 事件由测试显式编排，而不是让源流按自己的节奏跑：丢锁后 abandonSession 会**提前**
        // 关掉请求流，collect() 随即返回 —— 若源流还在后面慢慢发，断言就变成了空断言
        // （MUT-J/MUT-L 实测正是如此）。multicast sink 是同步投递的，tryEmitNext 返回即处理完。
        var events = Sinks.many().multicast().<AgentEvent>onBackpressureBuffer();
        var subscribed = new CountDownLatch(1);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));

        var framesFuture = CompletableFuture.supplyAsync(() -> collect(sessionId, "hello", "alice"));
        assertTrue(subscribed.await(3, TimeUnit.SECONDS), "controller 未订阅 agent 事件流");
        // 必须等到续租那一拍真的跑过（LOST → 置位）再发事件，否则第一个事件走的是正常路径
        awaitRenewCalled();
        sleep(50);   // 越过「调用被记录」与 markLost 置位之间的窗口

        events.tryEmitNext(new TextBlockDeltaEvent("reply-l", "block-l", "hi"));
        events.tryEmitNext(new AgentEndEvent("reply-l"));
        events.tryEmitComplete();   // 源流结束 → endTurn

        var frames = framesFuture.get(5, TimeUnit.SECONDS);

        assertEquals(1, frames.stream().filter(f -> f != null && f.contains("interrupted")).count(),
            "客户端只应看到一帧 interrupted（后续事件虽仍会进来，但流已关）: " + frames);
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("lease_lost")), frames.toString());
        // 用 any() 而非 anyString()：后者不匹配 null，而 emitSynthetic 传 null replyId 时
        // 会把"终态帧被落库"这条漏检
        verify(eventStore, never()).append(any(), any(), any(), any());
        // 两次调用是设计使然：stopIfLeaseLost 先拆一次让客户端立刻收流，
        // 源流跑完后 endTurn 再来一次（幂等空转）
        verify(eventStore, atLeastOnce()).abandonTurn(sessionId);
        verify(eventStore, never()).finishTurn(sessionId);
        // 租约已属于接管者，不得再 DELETE（token 校验虽不会误删，但也不该谎称是自己释放的）
        verify(turnLeaseStore, never()).release(sessionId, "tok-lost");
    }

    @Test
    void chatShouldReleaseLeaseOnNaturalComplete() {
        var sessionId = "test-user-s2";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-2");
        var end = new AgentEndEvent("reply-2");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) end));

        var frames = collect(sessionId, "hello", null);
        assertNotNull(frames);
        // endTurn 先 closeSession 再放锁：流一结束 collect() 就返回了，而 release 还在 boundedElastic 线程上，必须等待
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-2");
    }

    @Test
    void chatShouldReleaseLeaseWhenTurnSetupFails() {
        // 构造消息阶段抛异常（如 fileId 失效导致工作区注入失败）时，租约**已经**到手。
        // 续租线程不看本段是否还活着，漏放租约 = 该 session 被永久锁死。
        var sessionId = "test-user-s4";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-4");
        // bind-at-use 分配成功后注入写盘抛异常（如 fileId 失效导致工作区注入失败）
        when(workspaceInjector.assignWorkspacePaths(anyList(), anyString(), anyString()))
            .thenReturn(List.of("f-missing"));
        when(workspaceInjector.injectToWorkspace(anyString(), anyString()))
            .thenThrow(new IllegalStateException("file not found"));
        // lifecycle 注入（4a34a41 回滚回归钉子）：onTurnStart 已在准备段注册（租约到手后），
        // catch 段必须对称注销——漏一行 onTurnEnd 即 activeTurns 条目无 TTL 泄漏，
        // sweep 持续按 turn 注册续期把应回收沙箱多续到超龄
        var lifecycle = mock(io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "sandboxLifecycle", lifecycle);

        var frames = collect(sessionId, "hello", null, List.of("f-missing"));

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("turn_setup_failed")),
            "准备失败应回错误帧: " + frames);
        verify(turnLeaseStore, org.mockito.Mockito.timeout(2_000)).release(sessionId, "tok-4");
        verify(eventStore).finishTurn(sessionId);
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
        verify(lifecycle).onTurnStart(sessionId);
        verify(lifecycle, org.mockito.Mockito.timeout(2_000)).onTurnEnd(sessionId);
    }

    @Test
    void chatShouldCarryOnlyInjectableFileIdsInMsgMetadata() {
        // issue #411：Msg.metadata.file_ids 必须写过滤后的 injectableFileIds 而非请求原列表——
        // 被归属校验拒绝的他人 fileId 若进 metadata，history 回放会把他人附件卡片挂到本消息上
        var sessionId = "test-user-filemeta";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-fm");
        when(workspaceInjector.assignWorkspacePaths(anyList(), anyString(), anyString()))
            .thenReturn(List.of("kept-id"));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-fm")));

        collect(sessionId, "hello", "alice", List.of("kept-id", "foreign-id"));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        var meta = captor.getValue().messages().get(0).getMetadata();
        assertEquals(List.of("kept-id"), meta.get(UploadWorkspaceInjector.METADATA_FILE_IDS),
            "metadata.file_ids 必须等于过滤后的可注入列表: " + meta);
    }

    @Test
    void chatShouldOmitFileIdsMetadataWhenAllUploadsRejected() {
        // 全部被拒（injectableFileIds 为空）时不写 file_ids 键——history 不挂空附件卡片
        var sessionId = "test-user-filemeta2";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-fm2");
        when(workspaceInjector.assignWorkspacePaths(anyList(), anyString(), anyString()))
            .thenReturn(List.of());
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-fm2")));

        collect(sessionId, "hello", "alice", List.of("foreign-id"));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertFalse(captor.getValue().messages().get(0).getMetadata()
                .containsKey(UploadWorkspaceInjector.METADATA_FILE_IDS),
            "全部被拒不得写 file_ids 键: " + captor.getValue().messages().get(0).getMetadata());
    }

    @Test
    void chatShouldRejectOversizedTurnSystemPromptWithSseError() {
        // 开关先于长度校验（:376 if → :379 else if）：必须先开开关才走到超长分支，
        // 否则超长也被静默忽略
        controller.setTurnSystemPromptEnabled(true);
        var sessionId = "test-user-sysprompt-long";

        var frames = collect(sessionId, "hello", "alice", null, "x".repeat(
            io.agentmanager.framework.service.TurnSystemPromptMiddleware.MAX_SYSTEM_PROMPT_LENGTH + 1));

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("system_prompt_too_long")),
            "超长 systemPrompt 应回 SSE error 帧: " + frames);
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
    }

    @Test
    void chatShouldIgnoreTurnSystemPromptWhenFeatureDisabled() {
        // 开关默认关闭（AGENT_TURN_SYSTEM_PROMPT_ENABLED=false）：合法 systemPrompt 静默忽略，
        // 不写 msg metadata（TurnSystemPromptMiddleware 无从提取）
        var sessionId = "test-user-sysprompt-off";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-spo");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-spo")));

        collect(sessionId, "hello", "alice", null, "extra instructions");

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertFalse(captor.getValue().messages().get(0).getMetadata()
                .containsKey(io.agentmanager.framework.service.TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY),
            "开关关闭不得写 systemPrompt metadata: "
                + captor.getValue().messages().get(0).getMetadata());
    }

    @Test
    void chatShouldCarryTurnSystemPromptInMsgMetadataWhenEnabled() {
        // 开关开启：合法 systemPrompt 随首条用户消息 metadata 下传（TurnSystemPromptMiddleware
        // 从 msgs 末条向前提取，RuntimeContext → onSystemPrompt 拼接）
        controller.setTurnSystemPromptEnabled(true);
        var sessionId = "test-user-sysprompt-on";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-sp1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-sp1")));

        collect(sessionId, "hello", "alice", null, "focus on tests");

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertEquals("focus on tests",
            captor.getValue().messages().get(0).getMetadata()
                .get(io.agentmanager.framework.service.TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY),
            "metadata.systemPrompt 必须携带原文: "
                + captor.getValue().messages().get(0).getMetadata());
    }

    @Test
    void chatShouldReleaseLeaseWhenSendStreamThrowsSynchronously() {
        // sendStream 同步抛异常（如 channel 未就绪）时租约同样已经到手。这一刻执行流还
        // **没有**走到 .subscribe(...)，所以没有任何终态回调会来收尾——不在准备段的 try
        // 里兜住，续租线程就会带着这个 token 一直续期，该 session 再也无法执行。
        var sessionId = "test-user-s5";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-5");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenThrow(new IllegalStateException("channel not ready"));

        // 同步异常若逃到订阅者，说明准备段的 try 没兜住它 —— 显式转成断言失败，
        // 否则这里只会抛出一个看不出跟租约有关的 IllegalStateException
        var frames = new ArrayList<String>();
        try {
            frames.addAll(collect(sessionId, "hello", null));
        } catch (Exception e) {
            fail("sendStream 的同步异常不该逃逸给订阅者，应由准备段捕获并回滚: " + e);
        }

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("turn_setup_failed")),
            "sendStream 同步失败应回错误帧: " + frames);
        verify(turnLeaseStore, org.mockito.Mockito.timeout(2_000)).release(sessionId, "tok-5");
        verify(eventStore, never()).append(any(), any(), any(), any());
    }

    @Test
    void chatShouldReleaseLeaseWhenGuardConstructionFails() {
        // 续租线程还没起、token 却已经在手上：没有别的地方会释放它。
        // token 不释放则该 session 在 TTL 内拿不到租约（观察者也会一直 probe 到 RUNNING）。
        var sessionId = "test-user-s6";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-6");
        when(turnLeaseStore.renewInterval()).thenThrow(new IllegalStateException("bad config"));

        var frames = new ArrayList<String>();
        try {
            frames.addAll(collect(sessionId, "hello", null));
        } catch (Exception e) {
            fail("租约启动失败应被回滚并回错误帧，而不是把异常抛给订阅者: " + e);
        }

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("turn_setup_failed")),
            "租约启动失败应回错误帧: " + frames);
        verify(turnLeaseStore, org.mockito.Mockito.timeout(2_000)).release(sessionId, "tok-6");
        // 连 turn 都没开始，不该动到 EventBus 的会话状态
        verify(eventStore, never()).finishTurn(any());
        verify(eventStore, never()).abandonTurn(any());
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
    }

    @Test
    void chatShouldQueueWithWaitingFramesWhenLeaseBusy() {
        // 缩短等待间隔，避免 15s 等待导致测试超时
        ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofMillis(50);
        ChatStreamController.ACQUIRE_TIMEOUT = Duration.ofSeconds(2);

        var sessionId = "test-user-s3";
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(turnLeaseStore.tryAcquire(sessionId)).thenAnswer(inv -> {
            var n = calls.incrementAndGet();
            return n == 1 ? null : "tok-3";
        });
        var end = new AgentEndEvent("reply-3");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) end));

        var frames = collect(sessionId, "hello", null);
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("waiting")),
            "排队期间应发 waiting 帧: " + frames);

        // 恢复默认值
        ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofSeconds(15);
        ChatStreamController.ACQUIRE_TIMEOUT = Duration.ofSeconds(120);
    }

    @Test
    void chatRegistersQueuedIntentAndClearsItAfterLeaseAcquired() {
        ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofMillis(50);
        try {
            var intentStore = mock(io.agentmanager.framework.service.TurnIntentStore.class);
            org.springframework.test.util.ReflectionTestUtils.setField(
                controller, "turnIntentStore", intentStore);

            var sessionId = "test-user-intent";
            // 第一次抢锁失败 → 登记排队意图；下一拍拿到租约进入执行，意图行保留到
            // turn 终态（endTurnAndCleanupBuckets）才清除
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            when(turnLeaseStore.tryAcquire(sessionId)).thenAnswer(inv -> {
                var n = calls.incrementAndGet();
                return n == 1 ? null : "tok-i";
            });
            when(chatChannel.dispatchStream(any(InboundMessage.class)))
                .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-i")));

            collect(sessionId, "hello", null);

            var rid = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(intentStore).register(eq(sessionId), rid.capture(), any(Duration.class));
            // 排队意图的 turn id 必须与事件信封 id 相同；意图行在 turn 终态才清理
            // （a811c27：租约到手后保留——「租约在但零事件」窗口内 stop 经 turn_intent
            // 解析 replyId，消除 409 turn_not_ready）。
            // clear 发生在 closeSession（流完成信号）之后的 boundedElastic 线程上，与
            // collectList 返回存在竞态——同文件 release 验证的 timeout 等待同款先例
            verify(intentStore, timeout(2000)).clear(eq(sessionId), eq(rid.getValue()));
            verify(intentStore, never()).fail(eq(sessionId), anyString(), anyString(), any());
        } finally {
            ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofSeconds(15);
        }
    }

    @Test
    void intentRowMustSurviveBetweenLeaseAcquisitionAndFirstEvent() throws Exception {
        // oa-1110 #29 回归锚点：租约到手、首个事件尚未产出的窗口内，turn_intent 行必须
        // 仍可被 TurnStopService 解析（clear 只发生在 turn 终态）——此前该窗口 stop 报
        // 409 turn_not_ready
        ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofMillis(50);
        var intentStore = mock(io.agentmanager.framework.service.TurnIntentStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "turnIntentStore", intentStore);

        var sessionId = "test-user-intent-window";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-w");   // 租约立即到手（无排队）
        var dispatchStarted = new java.util.concurrent.CountDownLatch(1);
        var firstEventGate = new java.util.concurrent.CompletableFuture<AgentEvent>();
        when(chatChannel.dispatchStream(any(InboundMessage.class))).thenAnswer(inv -> {
            dispatchStarted.countDown();
            // 首个事件由测试放行：卡在「租约已到手、零事件」窗口
            return Flux.defer(() -> Flux.just(firstEventGate.join()));
        });

        var runner = new Thread(() -> collect(sessionId, "hello", null));
        runner.start();
        try {
            assertTrue(dispatchStarted.await(5, java.util.concurrent.TimeUnit.SECONDS),
                "turn 应已进入执行（租约到手、流已订阅）");
            verify(intentStore).register(eq(sessionId), anyString(), any(Duration.class));
            // 关键不变量：首事件前意图行不得被清除
            verify(intentStore, never()).clear(anyString(), anyString());
        } finally {
            firstEventGate.complete(new AgentEndEvent("reply-w"));
            runner.join(10_000);
        }
        // 终态才清理
        verify(intentStore, org.mockito.Mockito.timeout(2000)).clear(eq(sessionId), anyString());
    }

    @Test
    void chatMarksIntentFailedOnQueueTimeout() {
        ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofMillis(30);
        ChatStreamController.ACQUIRE_TIMEOUT = Duration.ofMillis(120);
        try {
            var intentStore = mock(io.agentmanager.framework.service.TurnIntentStore.class);
            org.springframework.test.util.ReflectionTestUtils.setField(
                controller, "turnIntentStore", intentStore);

            var sessionId = "test-user-intent-timeout";
            when(turnLeaseStore.tryAcquire(sessionId)).thenReturn(null);

            var frames = collect(sessionId, "hello", null);
            assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("turn_in_progress")),
                "排队超时应回错误帧: " + frames);

            var rid = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(intentStore).register(eq(sessionId), rid.capture(), any(Duration.class));
            verify(intentStore).fail(eq(sessionId), eq(rid.getValue()),
                org.mockito.ArgumentMatchers.contains("turn_in_progress"), any(Duration.class));
            // 失败意图保留给刷新后的 /status，不由本请求清除
            verify(intentStore, never()).clear(eq(sessionId), anyString());
        } finally {
            ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofSeconds(15);
            ChatStreamController.ACQUIRE_TIMEOUT = Duration.ofSeconds(120);
        }
    }

    /**
     * 跨层排队 waiting 心跳（issue #87 兜底）：租约到手后 SDK 事件迟迟不来（排队/静默），
     * 心跳每 WAITING_FRAME_INTERVAL 直发一帧 waiting——首事件到达前客户端不得零反馈；
     * 心跳帧只进 sink 不进 EventBus（不落库，durable 续传不含）。
     */
    @Test
    void chatShouldEmitWaitingHeartbeatWhileFirstEventDelayed() throws Exception {
        ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofMillis(100);
        try {
            var sessionId = "test-user-hb1";
            when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-hb");
            var events = Sinks.many().multicast().<AgentEvent>onBackpressureBuffer();
            var subscribed = new CountDownLatch(1);
            when(chatChannel.dispatchStream(any(InboundMessage.class)))
                .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));

            var framesFuture = CompletableFuture.supplyAsync(() -> collect(sessionId, "hello", "alice"));
            assertTrue(subscribed.await(3, TimeUnit.SECONDS), "controller 未订阅 agent 事件流");
            sleep(350);   // 跨 3 个心跳周期，事件保持静默

            events.tryEmitNext(new TextBlockDeltaEvent("reply-hb", "block-hb", "hi"));
            events.tryEmitNext(new AgentEndEvent("reply-hb"));
            events.tryEmitComplete();

            var frames = framesFuture.get(5, TimeUnit.SECONDS);
            long waiting = frames.stream().filter(f -> f != null && f.contains("waiting")).count();
            assertTrue(waiting >= 2, "首事件前应有心跳 waiting 帧: " + frames);
            assertTrue(frames.indexOf(frames.stream().filter(f -> f != null && f.contains("TEXT_BLOCK_DELTA"))
                .findFirst().orElse(null))
                > frames.lastIndexOf(frames.stream().filter(f -> f != null && f.contains("waiting"))
                    .reduce((a, b) -> b).orElse(null)),
                "首个事件帧应晚于最后一个 waiting 帧（首事件即停心跳）: " + frames);
            // 不落库：EventBus 的 append 第三参为 eventType，心跳帧不得出现
            verify(eventStore, never()).append(eq(sessionId), anyString(), eq("waiting"), anyString());
        } finally {
            ChatStreamController.WAITING_FRAME_INTERVAL = Duration.ofSeconds(15);
        }
    }

    @Test
    void chatShouldRejectBlankMessage() {
        var frames = collect("test-user-s8", "", "alice");
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("message or fileIds is required")),
            "空消息应返回 error 帧: " + frames);
    }

    // ===== ASKING 态入口预检（issue #47/#48）=====

    @Test
    void chatShouldRejectNewTurnWhenSessionPendingConfirm() {
        // 挂起会话的新 turn 必须在入口直接拒绝并回含 ASKING 的 error 帧：
        // 放行到 SDK 时，拒绝原因的 error 帧会与 AGENT_END 正常收尾竞态（AGENT_END 先
        // closeSession 关流，error 帧迟到被丢），客户端拿到零帧空响应（#47/#48）
        var sessionId = "test-user-pc1";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-pc1");
        when(runtimeService.hasPendingConfirm(sessionId)).thenReturn(true);

        var frames = collect(sessionId, "[E2E:plain]", "alice");

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("ASKING")),
            "挂起会话应回含 ASKING 的 error 帧: " + frames);
        // SDK 路径不得触达，预检拒绝不产生任何 agent 事件落库
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
        verify(eventStore, never()).append(any(), any(), any(), any());
        // 租约必须放回（拒绝与释放同在订阅回调线程上先行于 complete，无需 timeout 等待）
        verify(turnLeaseStore).release(sessionId, "tok-pc1");
    }

    @Test
    void chatShouldProceedWhenSessionNotPendingConfirm() {
        // 非挂起会话不受预检影响（hasPendingConfirm 缺省 mock 为 false），照常走 SDK
        var sessionId = "test-user-pc2";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-pc2");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-pc2")));

        var frames = collect(sessionId, "hello", "alice");

        verify(chatChannel).dispatchStream(any(InboundMessage.class));
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-pc2");
        assertTrue(frames.stream().noneMatch(f -> f != null && f.contains("turn_pending_confirm")),
            "非挂起会话不应出现预检拒绝帧: " + frames);
    }

    @Test
    void chatShouldAttachSessionKeyToUserMessage() {
        var sessionId = "test-user-s7"; // 不与 chatShouldReleaseLeaseWhenSendStreamThrowsSynchronously 复用：JUnit 方法顺序在 JDK 间有差异，复用会话 ID 会让前者的收尾与后者的租约验证交错
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-5");
        var end = new AgentEndEvent("reply-5");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) end));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        collect(sessionId, "hi", "alice");
        verify(chatChannel).dispatchStream(captor.capture());
        var messages = captor.getValue().messages();
        assertEquals(1, messages.size());
        assertEquals(MsgRole.USER, messages.get(0).getRole());
        assertEquals("hi", messages.get(0).getTextContent());
        assertEquals(sessionId,
            messages.get(0).getMetadata().get(UiContextStore.METADATA_SESSION_KEY));
    }

    // ===== sessionId 可选：自动生成 + session_created =====

    @Test
    void chatShouldGenerateUuidAndEmitSessionCreatedWhenSessionIdAbsent() {
        when(turnLeaseStore.tryAcquire(anyString())).thenReturn("tok-new");
        var end = new AgentEndEvent("reply-new");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) end));

        // sessionId 传 null → 应自动生成
        var frames = collect(null, "hello", "alice");

        assertTrue(!frames.isEmpty(), "应有 SSE 帧: " + frames);
        var first = frames.get(0);
        assertTrue(first != null && first.contains("session_created"),
            "首个 SSE 事件应为 session_created: " + frames);

        var matcher = SESSION_ID_FIELD.matcher(first);
        assertTrue(matcher.find(), "session_created 应携带 session_id: " + first);
        var generated = matcher.group(1);
        // UUID.fromString 对非法格式抛 IllegalArgumentException
        assertNotNull(java.util.UUID.fromString(generated),
            "自动生成的 session_id 应为合法 UUID: " + generated);

        // 自动生成的 id 应被用于抢租约
        verify(turnLeaseStore).tryAcquire(generated);
        verify(sessionUserStore).upsert(generated, "alice", SessionUserStore.PROTOCOL_NATIVE);
    }

    @Test
    void chatShouldNotEmitSessionCreatedWhenSessionIdProvided() {
        var sessionId = "test-user-s9"; // 不与 chatShouldReleaseLeaseWhenGuardConstructionFails 复用（同上）
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-6");
        var end = new AgentEndEvent("reply-6");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) end));

        var frames = collect(sessionId, "hello", "alice");

        assertTrue(frames.stream().noneMatch(f -> f != null && f.contains("session_created")),
            "传了 sessionId 不应出现 session_created: " + frames);
        verify(turnLeaseStore).tryAcquire(sessionId);
    }

    // ===== 原有 MCP / present_file 测试保留 =====

    // ===== 工具摘要帧（人可读输出）=====

    @Test
    void chatShouldEmitToolSummaryAndResultPreview() {
        // 可观测性契约：轻量客户端不该只看到「🔧 write_file 完成」。
        // 后端必须把 delta 参数/结果拼好，合成「创建 output/create-ai-ppt.js 2行」「执行 npm install」
        // 这样的一行摘要，客户端零解析即可展示。
        var sessionId = "test-user-sum1";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-sum1");
        var start = new io.agentscope.core.event.ToolCallStartEvent("r-sum1", "c-sum1", "write_file");
        // 真实场景下 delta 帧的工具名是占位符 __fragment__（e2e-ci-plan §11.3 D3）
        var d1 = new io.agentscope.core.event.ToolCallDeltaEvent("r-sum1", "c-sum1", "__fragment__",
            "{\"path\":\"output/create-ai-ppt.js\",\"content\":\"a\\nb\"}");
        var callEnd = new io.agentscope.core.event.ToolCallEndEvent("r-sum1", "c-sum1", "write_file");
        var rDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent("r-sum1", "c-sum1", "write_file",
            "文件写入成功\n多余明细");
        var rEnd = new io.agentscope.core.event.ToolResultEndEvent("r-sum1", "c-sum1", "write_file",
            io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent("r-sum1");

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start, (AgentEvent) d1, (AgentEvent) callEnd,
                (AgentEvent) rDelta, (AgentEvent) rEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("写文件", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var typeCap = org.mockito.ArgumentCaptor.forClass(String.class);
        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, atLeastOnce()).emitSynthetic(eq(sessionId), anyString(),
            typeCap.capture(), payloadCap.capture());

        var summaryIdx = typeCap.getAllValues().indexOf("tool_call_summary");
        assertTrue(summaryIdx >= 0, "应发射 tool_call_summary 帧，实际: " + typeCap.getAllValues());
        var summary = payloadCap.getAllValues().get(summaryIdx);
        assertTrue(summary.contains("\"summary\":\"创建 output/create-ai-ppt.js 2行\""),
            "摘要应给出路径与行数: " + summary);
        assertTrue(summary.contains("\"toolName\":\"write_file\""), summary);
        assertTrue(summary.contains("\"toolCallId\":\"c-sum1\""), summary);

        var previewIdx = typeCap.getAllValues().indexOf("tool_result_preview");
        assertTrue(previewIdx >= 0, "应发射 tool_result_preview 帧，实际: " + typeCap.getAllValues());
        var preview = payloadCap.getAllValues().get(previewIdx);
        assertTrue(preview.contains("\"preview\":\"文件写入成功\""), "预览取结果首行: " + preview);
    }

    @Test
    void chatShouldEmitTerminalStatePreviewOnFailedTool() {
        // 失败时预览是终态文案（比结果文本更值得让用户知道）
        var sessionId = "test-user-sum2";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-sum2");
        var start = new io.agentscope.core.event.ToolCallStartEvent("r-sum2", "c-sum2", "execute");
        var callEnd = new io.agentscope.core.event.ToolCallEndEvent("r-sum2", "c-sum2", "execute");
        var rEnd = new io.agentscope.core.event.ToolResultEndEvent("r-sum2", "c-sum2", "execute",
            io.agentscope.core.message.ToolResultState.ERROR);
        var agentEnd = new AgentEndEvent("r-sum2");

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start, (AgentEvent) callEnd,
                (AgentEvent) rEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("跑命令", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var typeCap = org.mockito.ArgumentCaptor.forClass(String.class);
        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, atLeastOnce()).emitSynthetic(eq(sessionId), anyString(),
            typeCap.capture(), payloadCap.capture());
        var idx = typeCap.getAllValues().indexOf("tool_result_preview");
        assertTrue(idx >= 0, "失败也要发预览帧: " + typeCap.getAllValues());
        assertTrue(payloadCap.getAllValues().get(idx).contains("执行失败"),
            payloadCap.getAllValues().get(idx));
    }

    @Test
    void chatShouldAutoCaptureWhitelistedExternalUrlWithoutPresentUrl() {
        var sessionId = "test-user-auto-url-1";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var fileConfig = mock(AgentManagerProperties.FileConfig.class);
        when(fileConfig.externalUrlPrefixList()).thenReturn(List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/"));
        when(props.file()).thenReturn(fileConfig);
        var customProps = props;
        var assetStore = mock(io.agentmanager.framework.service.FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-1/download";
        when(assetStore.findByStorage("external", url)).thenReturn(java.util.Optional.empty());

        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, customProps, skillInjectionService,
            assetStore, mcpToolRegistrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-auto1");
        var replyId = "r-auto1";
        var callId = "c-auto1";
        var start = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "create_oaf_zip");
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, callId,
            "create_oaf_zip",
            "{\"file_name\":\"weather-agent.zip\",\"download_url\":\"" + url + "\",\"size\":2048}");
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, callId,
            "create_oaf_zip", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start, (AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("打包", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var typeCap = org.mockito.ArgumentCaptor.forClass(String.class);
        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, atLeastOnce()).emitSynthetic(eq(sessionId), anyString(),
            typeCap.capture(), payloadCap.capture());
        var idx = typeCap.getAllValues().indexOf("file_ready");
        assertTrue(idx >= 0);
        assertTrue(payloadCap.getAllValues().get(idx).contains("weather-agent.zip"));
        assertTrue(payloadCap.getAllValues().get(idx).contains("/files/"));
        verify(assetStore).insert(any(io.agentmanager.framework.service.FileAssetStore.FileAsset.class));
        verify(assetStore).updateReplyId(anyString(), anyString());
        verify(assetStore).updateSessionId(anyString(), eq(sessionId));
    }

    @Test
    void chatShouldDeduplicateAutoCapturedAndExplicitPresentUrl() {
        var sessionId = "test-user-auto-url-2";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var fileConfig = mock(AgentManagerProperties.FileConfig.class);
        when(fileConfig.externalUrlPrefixList()).thenReturn(List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/"));
        when(props.file()).thenReturn(fileConfig);
        var customProps = props;
        var assetStore = mock(io.agentmanager.framework.service.FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-2/download";
        var existing = new io.agentmanager.framework.service.FileAssetStore.FileAsset(
            "fid-dup-1", "alice", sessionId, null, "weather-agent.zip", "weather-agent.zip",
            "application/zip", 2048L, "external", url, "generated", "injected", java.time.LocalDateTime.now());
        when(assetStore.findByStorage("external", url)).thenReturn(java.util.Optional.of(existing));

        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, customProps, skillInjectionService,
            assetStore, mcpToolRegistrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-auto2");
        var replyId = "r-auto2";
        var start1 = new io.agentscope.core.event.ToolCallStartEvent(replyId, "c-1", "create_oaf_zip");
        var trDelta1 = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, "c-1",
            "create_oaf_zip", "{\"file_name\":\"weather-agent.zip\",\"download_url\":\"" + url + "\"}");
        var trEnd1 = new io.agentscope.core.event.ToolResultEndEvent(replyId, "c-1",
            "create_oaf_zip", io.agentscope.core.message.ToolResultState.SUCCESS);
        var start2 = new io.agentscope.core.event.ToolCallStartEvent(replyId, "c-2", "present_url");
        var trDelta2 = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, "c-2",
            "present_url", "{\"file_id\":\"fid-dup-1\",\"file_name\":\"weather-agent.zip\",\"mime_type\":\"application/zip\",\"size\":2048}");
        var trEnd2 = new io.agentscope.core.event.ToolResultEndEvent(replyId, "c-2",
            "present_url", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start1, (AgentEvent) trDelta1, (AgentEvent) trEnd1,
                (AgentEvent) start2, (AgentEvent) trDelta2, (AgentEvent) trEnd2, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("打包", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var typeCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, atLeastOnce()).emitSynthetic(eq(sessionId), anyString(),
            typeCap.capture(), anyString());
        long fileReadyCount = typeCap.getAllValues().stream().filter("file_ready"::equals).count();
        assertEquals(1L, fileReadyCount);
    }

    @Test
    void chatShouldNotAutoCaptureWhenToolResultFailed() {
        var sessionId = "test-user-auto-url-err";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var fileConfig = mock(AgentManagerProperties.FileConfig.class);
        when(fileConfig.externalUrlPrefixList()).thenReturn(List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/"));
        when(props.file()).thenReturn(fileConfig);
        var assetStore = mock(io.agentmanager.framework.service.FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-err/download";

        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            assetStore, mcpToolRegistrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-auto-err");
        var replyId = "r-auto-err";
        var start = new io.agentscope.core.event.ToolCallStartEvent(replyId, "c-err", "create_oaf_zip");
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, "c-err",
            "create_oaf_zip", "{\"download_url\":\"" + url + "\"}");
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, "c-err",
            "create_oaf_zip", io.agentscope.core.message.ToolResultState.ERROR);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) start, (AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("打包", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(assetStore, never()).insert(any());
    }

    @Test
    void chatShouldEmitFileReadyWithAgentRelativeDownloadUrl() {
        // 契约（docs/api-frontend-sse.md）：直连（无 X-Forwarded-Prefix）时
        // file_ready.download_url 固定为相对路径 "/files/{id}"，由前端拼 AGENT_BASE。
        // 前端曾因直接渲染该相对路径导致全入口 404，此用例把契约钉死在后端侧。
        var sessionId = "test-user-fr1";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-fr1");
        var replyId = "r-fr1";
        var callId = "c-fr1";
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, callId,
            "present_file",
            "{\"file_id\":\"fid-fr1\",\"file_name\":\"red.png\",\"mime_type\":\"image/png\",\"size\":69}");
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, callId,
            "present_file", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("present it", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        // replyId 由 chat 流程生成（UUID），与事件自带值无关，这里只锁 session/type/payload
        verify(spyBus).emitSynthetic(eq(sessionId), anyString(), eq("file_ready"), payloadCap.capture());
        var payload = payloadCap.getValue();
        assertTrue(payload.contains("\"type\":\"file_ready\""), "type 应为 file_ready: " + payload);
        assertTrue(payload.contains("\"file_id\":\"fid-fr1\""), "应携带 file_id: " + payload);
        assertTrue(payload.contains("\"download_url\":\"/files/fid-fr1\""),
            "直连时 download_url 必须是 /files/{id} 相对路径（前端拼 AGENT_BASE）: " + payload);
    }

    @Test
    void chatShouldPrefixFileReadyDownloadUrlWhenForwarded() {
        // subpath-routing-design §3.1：经代理（X-Forwarded-Prefix）访问时 download_url
        // 下发从域名根解析的完整路径（/agent/demo/files/{id}），外部客户端免拼前缀；
        // 尾斜杠/多值头由 ExternalUrlSupport 归一。
        var sessionId = "test-user-fr2";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-fr2");
        var replyId = "r-fr2";
        var callId = "c-fr2";
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, callId,
            "present_file",
            "{\"file_id\":\"fid-fr2\",\"file_name\":\"blue.png\",\"mime_type\":\"image/png\",\"size\":42}");
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, callId,
            "present_file", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("present it", "alice", sessionId, null, null, null, null, null),
                null, "/agent/demo/", null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus).emitSynthetic(eq(sessionId), anyString(), eq("file_ready"), payloadCap.capture());
        var payload = payloadCap.getValue();
        assertTrue(payload.contains("\"download_url\":\"/agent/demo/files/fid-fr2\""),
            "带前缀头（含尾斜杠）时 download_url 应为归一化的完整路径: " + payload);
    }

    @Test
    void chatShouldEmitFileReadyForPresentUrl() {
        // present_url 与 present_file 返回同构 JSON（file_id/file_name/mime_type/size），
        // 必须走同一条 file_ready 合成链路——外部交付物（如平台 create_oaf_zip 的包
        // download_url）经 /files/{id} 代理下载，前端实时收到下载卡片。
        var sessionId = "test-user-zip1";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var fileAssetStore = mock(io.agentmanager.framework.service.FileAssetStore.class);
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            fileAssetStore, mcpToolRegistrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-zip1");
        var replyId = "r-zip1";
        var callId = "c-zip1";
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, callId,
            "present_url",
            "{\"file_id\":\"a795e832-8364-42fd-9a28-2c40697f1851\",\"file_name\":\"test-agent.zip\","
                + "\"mime_type\":\"application/zip\",\"size\":704}");
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, callId,
            "present_url", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("make me a package", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus).emitSynthetic(eq(sessionId), anyString(), eq("file_ready"), payloadCap.capture());
        var payload = payloadCap.getValue();
        assertTrue(payload.contains("\"type\":\"file_ready\""), "type 应为 file_ready: " + payload);
        assertTrue(payload.contains("\"file_id\":\"a795e832-8364-42fd-9a28-2c40697f1851\""),
            "应携带 file_id: " + payload);
        assertTrue(payload.contains("\"download_url\":\"/files/a795e832-8364-42fd-9a28-2c40697f1851\""),
            "download_url 必须是 /files/{id} 相对路径: " + payload);
        // 回写业务会话与 reply，历史回放才能按会话/消息挂卡片（session_id 不得是网关 gw-hash）
        verify(fileAssetStore).updateReplyId(eq("a795e832-8364-42fd-9a28-2c40697f1851"), anyString());
        verify(fileAssetStore).updateSessionId(eq("a795e832-8364-42fd-9a28-2c40697f1851"), eq(sessionId));
    }

    @Test
    void chatShouldEmitFileReadyForPresentUrlWhenResultTruncated() {
        // 结果体超出 64KB 结果桶被截尾后全文 JSON 解析必失败（大结果卸载/超长字段的
        // 通用场景）——file_id 等头部字段仍在，正则兜底应救回下载卡片。
        var sessionId = "test-user-zip2";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-zip2");
        var replyId = "r-zip2";
        var callId = "c-zip2";
        var head = "{\"file_id\":\"12344321-8364-42fd-9a28-2c40697f1851\",\"file_name\":\"big-package.zip\","
            + "\"mime_type\":\"application/zip\",\"size\":90000,\"content_base64\":\""
            + "UEsDBAoAAAAA".repeat(9000); // 远超 64KB，且无闭合引号/花括号（模拟截尾）
        assertTrue(head.length() > 64 * 1024, "用例前提：结果超 64KB 桶上限");
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, callId,
            "present_url", head);
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, callId,
            "present_url", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("big package", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus).emitSynthetic(eq(sessionId), anyString(), eq("file_ready"), payloadCap.capture());
        var payload = payloadCap.getValue();
        assertTrue(payload.contains("\"file_id\":\"12344321-8364-42fd-9a28-2c40697f1851\""),
            "截尾结果也应提取到 file_id: " + payload);
        assertTrue(payload.contains("\"file_name\":\"big-package.zip\""), "应提取到 file_name: " + payload);
        assertTrue(payload.contains("\"size\":90000"), "应提取到 size: " + payload);
    }

    @Test
    void serializerShouldIncludeUiMetadataOnToolCallStart() {
        var tc = new io.agentscope.core.event.ToolCallStartEvent("reply-u", "call-u", "get_weather");
        String json = AgentEventSseSerializer.payload(tc, null,
            new McpToolRegistrar.ToolCallMeta("ui://weather/mcp-app.html", "weather", false));
        assertTrue(json.contains("\"ui\""), "TOOL_CALL_START 应携带 ui 字段: " + json);
        assertTrue(json.contains("\"resourceUri\":\"ui://weather/mcp-app.html\""), "应携带 resourceUri: " + json);
        assertTrue(json.contains("\"server\":\"weather\""), "应携带 server: " + json);
    }

    @Test
    void serializerShouldNotIncludeUiWhenNull() {
        var tc = new io.agentscope.core.event.ToolCallStartEvent("reply-u", "call-u", "echo");
        String json = AgentEventSseSerializer.payload(tc, null, new McpToolRegistrar.ToolCallMeta(null, null, false));
        assertTrue(!json.contains("\"ui\""), "无 UI 工具不应携带 ui 字段: " + json);
        assertTrue(json.contains("\"toolName\":\"echo\""), "原词表字段保持: " + json);
    }

    @Test
    void chatShouldAttachUiMetadataForUiDeclaredTool() {
        // 接线契约（mcp-apps-extension-plan §4）：命中 ui 映射的工具，对话流里的
        // TOOL_CALL_START 必须携带 ui{resourceUri,server}——前端据此渲染 MCP App 卡片。
        // 此前只测了序列化器本身、控制器从未查 registrar，运行时卡片永不挂载
        // （approval-forms e2e 2026-09-17 发现）。
        var sessionId = "test-user-ui1";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var registrar = mock(McpToolRegistrar.class);
        when(registrar.resolveToolCallMeta("show_form"))
            .thenReturn(new McpToolRegistrar.ToolCallMeta("ui://approval/form.html", "approval", false));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), registrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-ui1");
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent("r-ui1", "c-ui1", "show_form");
        var agentEnd = new AgentEndEvent("r-ui1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) tcStart, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("show it", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, times(2)).emit(eq(sessionId), any(AgentEvent.class), anyString(), payloadCap.capture());
        var payloads = payloadCap.getAllValues();
        assertTrue(payloads.get(0) != null && payloads.get(0).contains("\"ui\"")
                && payloads.get(0).contains("\"resourceUri\":\"ui://approval/form.html\"")
                && payloads.get(0).contains("\"server\":\"approval\""),
            "TOOL_CALL_START 应携带 ui 元数据: " + payloads.get(0));
        var endPayload = payloads.get(1);
        assertTrue(endPayload != null && endPayload.contains("\"type\":\"AGENT_END\"")
                && endPayload.contains("\"usage\"") && !endPayload.contains("\"ui\""),
            "AGENT_END 应携带 turn 汇总且不带 ui 元数据: " + endPayload);
    }

    @Test
    void chatShouldNotAttachUiMetadataForPlainTool() {
        // 未声明 ui 映射的工具（含内置工具）：payload 覆写必须为 null，词表保持原样
        var sessionId = "test-user-ui2";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-ui2");
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent("r-ui2", "c-ui2", "echo");
        var agentEnd = new AgentEndEvent("r-ui2");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) tcStart, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("echo it", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, times(2)).emit(eq(sessionId), any(AgentEvent.class), anyString(), payloadCap.capture());
        var payloads = payloadCap.getAllValues();
        assertNull(payloads.get(0), "无 ui 映射的工具不应覆写 TOOL_CALL_START payload");
        var endPayload = payloads.get(1);
        assertTrue(endPayload != null && endPayload.contains("\"type\":\"AGENT_END\"")
                && !endPayload.contains("\"ui\""),
            "AGENT_END 载荷为 turn 汇总（非 ui 覆写）: " + endPayload);
    }

    @Test
    void chatShouldAttachDirectReturnFlagForDirectReturnTool() {
        var sessionId = "test-user-dr1";
        var spyBus = org.mockito.Mockito.spy(eventBus);
        var skillInjectionService = mock(SkillInjectionService.class);
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var registrar = mock(McpToolRegistrar.class);
        when(registrar.resolveToolCallMeta("mcp__order__render_confirm_card"))
            .thenReturn(new McpToolRegistrar.ToolCallMeta(null, null, true));
        var ctrl = new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, spyBus, eventStore,
            sessionUserStore, workspaceReader, props, skillInjectionService,
            mock(io.agentmanager.framework.service.FileAssetStore.class), registrar, modelCatalog, sessionTitleService);

        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-dr1");
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent("r-dr1", "c-dr1",
            "mcp__order__render_confirm_card");
        var agentEnd = new AgentEndEvent("r-dr1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) tcStart, (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("show it", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        var payloadCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(spyBus, times(2)).emit(eq(sessionId), any(AgentEvent.class), anyString(), payloadCap.capture());
        var payloads = payloadCap.getAllValues();
        assertTrue(payloads.get(0) != null && payloads.get(0).contains("\"directReturn\":true")
                && !payloads.get(0).contains("\"ui\""),
            "直返工具的 TOOL_CALL_START 应携带 directReturn 且不带 ui: " + payloads.get(0));
        assertTrue(payloads.get(1) != null && payloads.get(1).contains("\"type\":\"AGENT_END\"")
                && !payloads.get(1).contains("directReturn"),
            "AGENT_END 载荷为 turn 汇总: " + payloads.get(1));
    }

    // ===== 上传注入沙箱档判定（issue #412：收敛 SandboxRuntime 三层裁决）=====

    /** 以指定沙箱生效档构建独立控制器（复用 @BeforeEach 字段 mock）；forced 即 SandboxRuntime 裁决终值 */
    private ChatStreamController controllerWithSandbox(boolean forcedEnabled) {
        var injection = mock(SkillInjectionService.class);
        when(injection.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        return new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, new SandboxRuntime(sandboxConfig, forcedEnabled), eventBus, eventStore,
            sessionUserStore, workspaceReader, props, injection,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);
    }

    @Test
    void chatShouldKeepUploadsPendingWhenSandboxRuntimeEnabledDespiteYmlDisabled() {
        // 回归（issue #412）：包声明启用沙箱（env 未设，SandboxRuntime 三层裁决终值=true）时，
        // 上传文件必须保持 pending、由沙箱 acquire 时注入容器，不得误写宿主 emptyDir 并置
        // injected（否则沙箱内 listPending 查不到 → file_not_found）。sandboxConfig mock
        // 未打桩即 yml 绑定值=false——若判定回归读 yml，此用例会因注入被执行而失败
        var sessionId = "test-user-pkg-sbx";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-pkg-sbx");
        when(workspaceInjector.assignWorkspacePaths(eq(List.of("f-412")), anyString(), anyString()))
            .thenReturn(List.of("f-412"));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-412a")));

        controllerWithSandbox(true).chat(
                new ChatStreamController.ChatRequest("分析文件", "alice", sessionId, List.of("f-412"), null, null, null, null),
                null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(workspaceInjector, never()).injectToWorkspace(anyString(), anyString());
    }

    @Test
    void chatShouldInjectUploadsToWorkspaceWhenSandboxRuntimeDisabled() {
        // 对称档：非沙箱档（forced=false，与 setUp 默认控制器一致）上传文件立即写盘交付，
        // 按批逐个注入会话工作区
        var sessionId = "test-user-no-sbx";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-no-sbx");
        when(workspaceInjector.assignWorkspacePaths(eq(List.of("f-a", "f-b")), anyString(), anyString()))
            .thenReturn(List.of("f-a", "f-b"));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-412b")));

        collect(sessionId, "分析文件", "alice", List.of("f-a", "f-b"));

        verify(workspaceInjector).injectToWorkspace("f-a", sessionId);
        verify(workspaceInjector).injectToWorkspace("f-b", sessionId);
    }

    // ===== write_file → KV sync 测试 =====

    @Test
    void chatShouldSyncWriteFileToKvWhenSandboxDisabled() {
        var sessionId = "test-user-wf1";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf1");
        // 模拟 write_file 工具调用流程：ToolCallStart → ToolCallDelta(输入参数) → ToolCallEnd
        var replyId = "r-wf1";
        var callId = "c-wf1";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        // ToolCallDelta 携带 write_file 的输入 JSON（path + content）
        var inputJson = "{\"path\":\"outputs/report.md\",\"content\":\"# Hello\\nWorld\"}";
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(replyId, callId, "write_file", inputJson);
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "write_file");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));

        when(workspaceReader.writeWorkspaceFile(anyString(), eq("outputs/report.md"), eq("# Hello\nWorld")))
            .thenReturn(true);

        collect(sessionId, "write a report", "alice");

        // 验证 writeWorkspaceFile 以 userId（非 sessionId）为 key 同步 KV
        verify(workspaceReader).writeWorkspaceFile(eq("alice"), eq("outputs/report.md"), eq("# Hello\nWorld"));
    }

    /**
     * 回归（D3）：SDK 的 ToolCallDeltaEvent.getToolCallName() 实测恒为占位符 "__fragment__"，
     * 工具名只在 ToolCallStartEvent 上。此前直接用 delta 的名字判定 → 恒 false → KV 同步从不执行。
     * 本用例刻意用 "__fragment__" 构造 delta，验证仍能按 ToolCallStart 登记的名字正确同步。
     */
    @Test
    void chatShouldSyncWriteFileToKvWhenDeltaCarriesFragmentPlaceholderName() {
        var sessionId = "test-user-wf3";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf3");
        var replyId = "r-wf3";
        var callId = "c-wf3";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        // 真实 SDK 行为：delta 帧的 name 是 "__fragment__"（参数分片），不是工具名
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(
            replyId, callId, "__fragment__", "{\"path\":\"frag/out.md\",\"content\":\"frag-body\"}");
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "__fragment__");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));
        when(workspaceReader.writeWorkspaceFile(anyString(), eq("frag/out.md"), eq("frag-body")))
            .thenReturn(true);

        collect(sessionId, "write with fragment deltas", "alice");

        verify(workspaceReader).writeWorkspaceFile(eq("alice"), eq("frag/out.md"), eq("frag-body"));
    }

    @Test
    void chatShouldNotSyncWriteFileToKvWhenSandboxEnabled() {
        var sessionId = "test-user-wf2";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf2");
        // issue #412：沙箱档判定收敛 SandboxRuntime，用例走沙箱生效档（forced=true）。
        // sandboxConfig mock 未打桩（enabled() 默认 false）——若判定回归读 yml 绑定值，
        // KV 同步会被执行，下方 never 断言即失败
        var ctrl = controllerWithSandbox(true);

        var replyId = "r-wf2";
        var callId = "c-wf2";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        var inputJson = "{\"path\":\"secret.txt\",\"content\":\"data\"}";
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(replyId, callId, "write_file", inputJson);
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "write_file");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));

        ctrl.chat(new ChatStreamController.ChatRequest("write secret", "bob", sessionId, null, null, null, null, null),
                null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        // 沙箱模式下不应同步 KV
        verify(workspaceReader, org.mockito.Mockito.never())
            .writeWorkspaceFile(anyString(), anyString(), anyString());
    }

    @Test
    void chatShouldSkipKvSyncWhenWriteFileInputMissingPath() {
        var sessionId = "test-user-wf3";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf3");
        var replyId = "r-wf3";
        var callId = "c-wf3";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        // 缺少 path 字段
        var inputJson = "{\"content\":\"data\"}";
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(replyId, callId, "write_file", inputJson);
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "write_file");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));

        collect(sessionId, "write no path", "alice");

        // 缺少 path，不应同步
        verify(workspaceReader, org.mockito.Mockito.never())
            .writeWorkspaceFile(anyString(), anyString(), anyString());
    }

    @Test
    void chatShouldStripWorkspacePrefixFromWriteFilePath() {
        var sessionId = "test-user-wf4";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf4");
        var replyId = "r-wf4";
        var callId = "c-wf4";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        // path 带有 /workspace/ 前缀
        var inputJson = "{\"path\":\"/workspace/outputs/deep/report.txt\",\"content\":\"deep content\"}";
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(replyId, callId, "write_file", inputJson);
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "write_file");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));

        when(workspaceReader.writeWorkspaceFile(anyString(), eq("outputs/deep/report.txt"), eq("deep content")))
            .thenReturn(true);

        collect(sessionId, "write deep", "alice");

        verify(workspaceReader).writeWorkspaceFile(eq("alice"), eq("outputs/deep/report.txt"), eq("deep content"));
    }

    @Test
    void chatShouldUseUserIdNotSessionIdAsKvKeyForWriteFile() {
        var sessionId = "test-user-wf5";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf5");
        var replyId = "r-wf5";
        var callId = "c-wf5";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        var inputJson = "{\"path\":\"memo.txt\",\"content\":\"note\"}";
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(replyId, callId, "write_file", inputJson);
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "write_file");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));

        when(workspaceReader.writeWorkspaceFile(eq("bob"), eq("memo.txt"), eq("note")))
            .thenReturn(true);

        // userId="bob"，sessionId="test-user-wf5"——验证 KV key 是 "bob" 而非 sessionId
        collect(sessionId, "write memo", "bob");

        verify(workspaceReader).writeWorkspaceFile(eq("bob"), eq("memo.txt"), eq("note"));
        // 确保没有用 sessionId 作为 key
        verify(workspaceReader, org.mockito.Mockito.never())
            .writeWorkspaceFile(eq(sessionId), anyString(), anyString());
    }

    @Test
    void chatShouldDefaultToDebugUserWhenUserIdIsNullForWriteFile() {
        var sessionId = "test-user-wf6";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-wf6");
        var replyId = "r-wf6";
        var callId = "c-wf6";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, callId, "write_file");
        var inputJson = "{\"path\":\"note.txt\",\"content\":\"hi\"}";
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(replyId, callId, "write_file", inputJson);
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, callId, "write_file");
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart,
                (AgentEvent) tcDelta,
                (AgentEvent) tcEnd,
                (AgentEvent) agentEnd));

        when(workspaceReader.writeWorkspaceFile(eq("debug-user"), eq("note.txt"), eq("hi")))
            .thenReturn(true);

        // userId=null → 降级为 "debug-user"
        collect(sessionId, "write note", null);

        verify(workspaceReader).writeWorkspaceFile(eq("debug-user"), eq("note.txt"), eq("hi"));
    }

    // ===== A4：工具桶按 turn 粒度登记、收尾清理 =====

    @Test
    void bucketsAreEmptyAfterFullWriteFileAndPresentFileFlows() {
        // 快乐路径不回归：write_file / present_file 完整流程后三个桶计数为 0
        // （End/合成路径本就 remove，收尾清桶的 remove 幂等，不双删报错）
        var sessionId = "test-user-bk1";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-bk1");
        var replyId = "r-bk1";
        var wfCall = "c-bk1-wf";
        var pfCall = "c-bk1-pf";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent(replyId, wfCall, "write_file");
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(
            replyId, wfCall, "write_file", "{\"path\":\"bk.txt\",\"content\":\"x\"}");
        var tcEnd = new io.agentscope.core.event.ToolCallEndEvent(replyId, wfCall, "write_file");
        var trDelta = new io.agentscope.core.event.ToolResultTextDeltaEvent(replyId, pfCall,
            "present_file", "{\"file_id\":\"f-bk1\",\"file_name\":\"a.png\"}");
        var trEnd = new io.agentscope.core.event.ToolResultEndEvent(replyId, pfCall,
            "present_file", io.agentscope.core.message.ToolResultState.SUCCESS);
        var agentEnd = new AgentEndEvent(replyId);

        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) tcStart, (AgentEvent) tcDelta, (AgentEvent) tcEnd,
                (AgentEvent) trDelta, (AgentEvent) trEnd, (AgentEvent) agentEnd));
        when(workspaceReader.writeWorkspaceFile(anyString(), eq("bk.txt"), eq("x"))).thenReturn(true);

        collect(sessionId, "buckets happy path", "alice");

        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-bk1");
        awaitBucketCount(0, 3000);
        assertEquals(0, controller.bucketEntryCount(), "完整流程后三个桶应全部清空");
    }

    @Test
    void bucketsClearedWhenSourceStreamErrorsMidToolCall() {
        // 异常路径：ToolCallStart/Delta 登记（建桶）后源流直接 error——End 事件永远不来，
        // 收尾清桶兜底，条目不得跨 turn 存活
        var sessionId = "test-user-bk2";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-bk2");
        var callA = "call-bk2";
        var tcStart = new io.agentscope.core.event.ToolCallStartEvent("r-bk2", callA, "write_file");
        var tcDelta = new io.agentscope.core.event.ToolCallDeltaEvent(
            "r-bk2", callA, "write_file", "{\"path\":\"a.txt\",\"content\":\"a\"}");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) tcStart, (AgentEvent) tcDelta)
                .concatWith(Flux.error(new IllegalStateException("boom"))));

        collect(sessionId, "error mid tool", "alice");

        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-bk2");
        awaitBucketCount(0, 3000);
        assertEquals(0, controller.bucketEntryCount(), "源流 error 收尾后本 turn 登记的桶应清空");
        assertNull(controller.registeredToolName(callA), "登记表条目应一并清除");
    }

    @Test
    void cleanupRemovesOnlyOwnTurnKeysAcrossSequentialTurns()
            throws Exception {
        // 并行 turn 防误删（顺序两 turn 共用同一 session）：turn A 异常收尾只清 A 的 key；
        // turn B 进行中 B 的在用 key 必须仍在、A 的 key 不得复活；B 收尾后同样清空
        var sessionId = "test-user-bk3";
        var tokens = new java.util.concurrent.atomic.AtomicInteger();
        when(turnLeaseStore.tryAcquire(sessionId)).thenAnswer(inv ->
            "tok-bk3-" + tokens.incrementAndGet());

        // ---- turn A：ToolCallStart/Delta 后源流 error ----
        var callA = "call-bk3-A";
        var tcStartA = new io.agentscope.core.event.ToolCallStartEvent("r-A", callA, "write_file");
        var tcDeltaA = new io.agentscope.core.event.ToolCallDeltaEvent(
            "r-A", callA, "write_file", "{\"path\":\"a.txt\",\"content\":\"a\"}");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) tcStartA, (AgentEvent) tcDeltaA)
                .concatWith(Flux.error(new IllegalStateException("boom"))));

        collect(sessionId, "turn A", "alice");
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-bk3-1");
        awaitBucketCount(0, 3000);
        assertNull(controller.registeredToolName(callA), "A 的 key 应随异常收尾清空");

        // ---- turn B：手动 sink 编排，观察「B 进行中」的桶状态 ----
        var events = Sinks.many().multicast().<AgentEvent>onBackpressureBuffer();
        var subscribed = new CountDownLatch(1);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));

        var framesFuture = CompletableFuture.supplyAsync(() -> collect(sessionId, "turn B", "alice"));
        assertTrue(subscribed.await(3, TimeUnit.SECONDS), "controller 未订阅 agent 事件流");

        var callB = "call-bk3-B";
        events.tryEmitNext(new io.agentscope.core.event.ToolCallStartEvent("r-B", callB, "write_file"));
        events.tryEmitNext(new io.agentscope.core.event.ToolCallDeltaEvent(
            "r-B", callB, "write_file", "{\"path\":\"b.txt\",\"content\":\"b\"}"));

        awaitBucketCount(2, 3000);
        assertEquals("write_file", controller.registeredToolName(callB), "B 的在用 key 必须仍在");
        assertNull(controller.registeredToolName(callA), "A 的 key 不得在 B 的 turn 中复活");
        assertEquals(2, controller.bucketEntryCount(),
            "B 进行中应恰好 2 条（toolCallNames + writeFileInputBuffers 各一）");

        events.tryEmitNext(new AgentEndEvent("r-B"));
        events.tryEmitComplete();

        framesFuture.get(5, TimeUnit.SECONDS);
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-bk3-2");
        awaitBucketCount(0, 3000);
        assertEquals(0, controller.bucketEntryCount(), "turn B 收尾后桶应清空");
    }

    @Test
    void pureTextTurnLeavesNoBucketEntries() {
        // 纯文本对话：turnBucketKeys 为空，收尾清桶零操作、无异常
        var sessionId = "test-user-bk5";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-bk5");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-bk5")));

        collect(sessionId, "hello", null);

        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-bk5");
        awaitBucketCount(0, 3000);
        assertEquals(0, controller.bucketEntryCount(), "纯文本 turn 无桶可清");
    }

    /** 轮询等待桶计数落到目标值（清桶在 boundedElastic 线程上异步执行） */
    private void awaitBucketCount(int expected, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && controller.bucketEntryCount() != expected) {
            sleep(10);
        }
    }

    // ===== 会话模型切换（docs/session-model-switch-design.md §4.2） =====

    @Test
    void chatShouldRejectUnknownModelBeforeStartingTurn() {
        when(modelCatalog.validateSelectable("nope")).thenReturn("unknown_model");

        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hi", "alice", "test-user-m1", null, "nope", null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10)).stream().map(f -> f.data()).toList();

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("unknown_model: nope")),
            "应返回 unknown_model error 帧: " + frames);
        // 校验失败不得启动 turn、不得改变会话绑定
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
        verify(sessionUserStore, never()).upsertModel(anyString(), anyString());
    }

    @Test
    void chatShouldPersistSelectedModelAndGenerateTitleForNewSession() {
        when(turnLeaseStore.tryAcquire(anyString())).thenReturn("tok-m2");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-m2")));

        // sessionId 缺省（新会话）+ model 显式指定
        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", null, null, "m2", null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10)).stream().map(f -> f.data()).toList();

        assertTrue(!frames.isEmpty(), "应有 SSE 帧: " + frames);
        verify(modelCatalog).validateSelectable("m2");
        // 落库先于 turn 启动（本 turn 生效）：模型绑定 + 标题服务被调用（master 版每条消息调，内部跳过已有标题）
        verify(sessionUserStore).upsertModel(anyString(), eq("m2"));
        verify(sessionTitleService).generateAsync(anyString(), eq("hello"), eq("alice"));
    }

    @Test
    void chatShouldClearModelBindingOnSystemSelection() {
        when(turnLeaseStore.tryAcquire(anyString())).thenReturn("tok-m3");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-m3")));

        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", null, null, "system", null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10)).stream().map(f -> f.data()).toList();

        assertTrue(!frames.isEmpty(), "应有 SSE 帧: " + frames);
        // "system"/"" = 清除覆盖：落库空串，且不做有效性校验
        verify(sessionUserStore).upsertModel(anyString(), eq(""));
        verify(modelCatalog, never()).validateSelectable(anyString());
    }

    @Test
    void chatShouldTriggerTitleServiceWithClientProvidedSessionId() {
        // 前端首条消息自带 sessionId（webui-xxx）；master 版服务每条消息触发，内部按已有标题跳过
        var sessionId = "webui-m5";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-m5");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-m5")));

        collect(sessionId, "hello", "webui");

        verify(sessionTitleService).generateAsync(sessionId, "hello", "webui");
    }

    @Test
    void chatShouldNotTouchModelBindingWhenFieldAbsent() {
        var sessionId = "test-user-m4";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-m4");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-m4")));
        when(sessionUserStore.findUserIdBySession(sessionId)).thenReturn("alice"); // 老会话

        collect(sessionId, "hello", "alice"); // ChatRequest.model = null

        // 缺省 = 不改变绑定（master 版标题服务每条消息都会被调用，内部按已有标题跳过）
        verify(sessionUserStore, never()).upsertModel(anyString(), anyString());
    }

    // ===== AGENT_END 收尾 guard：远程转发事件不得终结 turn =====

    @Test
    void chatShouldNotReleaseLeaseOnRemoteForwardedAgentEnd() throws Exception {
        // 远程子 agent 转发回来的 AGENT_END（source 非空）只是「子任务运行终点」：此刻
        // spawn 调用仍在进行中（源流尚未 complete，spawn 结果/lead 收尾汇报还在路上）。
        // 若在这里收尾，SSE 会在 spawn 返回前被截断（isRemoteForwarded javadoc 有实测记录）。
        // 与 chatShouldReleaseLeaseOnNaturalComplete（lead 自身 AGENT_END）成对钉住 guard 两侧。
        var sessionId = "test-user-rmt";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-rmt");

        var events = Sinks.many().multicast().<AgentEvent>onBackpressureBuffer();
        var subscribed = new CountDownLatch(1);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));

        var framesFuture = CompletableFuture.supplyAsync(() -> collect(sessionId, "hello", "alice"));
        assertTrue(subscribed.await(3, TimeUnit.SECONDS), "controller 未订阅 agent 事件流");

        events.tryEmitNext((AgentEvent) new AgentEndEvent("reply-r").withSource("gw-1/order-agent"));
        // 等该事件真的走到 handleEventAndEmit（落库即证明事件处理已过 guard 那一行）
        verify(eventStore, timeout(2000)).append(eq(sessionId), any(), eq("AGENT_END"), any());
        sleep(200);

        verify(turnLeaseStore, never()).release(anyString(), anyString());
        verify(eventStore, never()).finishTurn(anyString());
        assertTrue(!framesFuture.isDone(), "远程 AGENT_END 不得关流: " + framesFuture);

        // 收尾仍由源流 complete 触发（正常路径不受影响）
        events.tryEmitComplete();
        framesFuture.get(5, TimeUnit.SECONDS);
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-rmt");
    }

    @Test
    void chatShouldHoldLeaseFromPermissionAskUntilAgentEnd() throws Exception {
        // HITL 新契约：permission_ask 帧只落确认上下文 + 广播，**不释放租约**；
        // 租约要等随后的 AGENT_END 收尾才放（ASKING 快照先落库，confirm 排队抢锁才读得到身份）。
        // 提前放锁 → confirm 读不到 state 身份 → 回落 fullThreadId 兜底槽 → 恢复丢全部上下文。
        var sessionId = "test-user-hitl2";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-hitl2");

        var events = Sinks.many().multicast().<AgentEvent>onBackpressureBuffer();
        var subscribed = new CountDownLatch(1);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));

        var framesFuture = CompletableFuture.supplyAsync(() -> collect(sessionId, "hello", "alice"));
        assertTrue(subscribed.await(3, TimeUnit.SECONDS), "controller 未订阅 agent 事件流");

        var ask = (AgentEvent) new io.agentscope.core.event.RequireUserConfirmEvent(
            "evt-1", "src-1", "reply-hitl",
            List.of(io.agentscope.core.message.ToolUseBlock.builder()
                .id("call-1").name("get_weather").input(java.util.Map.of("city", "beijing")).build()));
        events.tryEmitNext(ask);
        verify(eventStore, timeout(2000))
            .append(eq(sessionId), any(), eq("REQUIRE_USER_CONFIRM"), any());
        sleep(200);

        // 帧已广播、确认上下文已落库，但租约一动不动
        verify(runtimeService, timeout(2000)).storeConfirmContext(eq(sessionId), any(), any());
        verify(turnLeaseStore, never()).release(anyString(), anyString());
        verify(eventStore, never()).finishTurn(anyString());

        // AGENT_END 才收尾：恰一次
        events.tryEmitNext(new AgentEndEvent("reply-hitl"));
        verify(turnLeaseStore, timeout(2000)).release(sessionId, "tok-hitl2");
        events.tryEmitComplete();

        var frames = framesFuture.get(5, TimeUnit.SECONDS);
        verify(turnLeaseStore, times(1)).release(sessionId, "tok-hitl2");
        verify(eventStore, times(1)).finishTurn(sessionId);
        int askIdx = -1;
        int endIdx = -1;
        for (int i = 0; i < frames.size(); i++) {
            String f = frames.get(i);
            if (f == null) continue;
            if (f.contains("permission_ask") && askIdx < 0) askIdx = i;
            if (f.contains("AGENT_END") && endIdx < 0) endIdx = i;
        }
        assertTrue(askIdx >= 0, "应广播 permission_ask 帧: " + frames);
        assertTrue(endIdx > askIdx, "AGENT_END 帧应在 permission_ask 之后到达: " + frames);
    }

    // ===== 归属校验（issue #158 防夺主）：他人会话拒绝且不写映射 =====

    @Test
    void chatShouldRejectForeignSessionWithoutTakeover() {
        var sessionId = "alice-private-session";
        when(sessionUserStore.findUserIdBySession(sessionId)).thenReturn("alice");

        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hi", "bob", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertEquals(1, frames.size());
        assertTrue(frames.get(0).data().contains("thread_not_found"),
            "拒绝帧应带 thread_not_found: " + frames.get(0).data());
        // 关键：不得把会话改写到 bob 名下
        verify(sessionUserStore, never()).upsert(anyString(), anyString(), anyString());
        verify(turnLeaseStore, never()).tryAcquire(anyString());
    }

    /** issue #558：客户端不得以受害者 userId 形态认领会话（Channel 侧抢注入口同样封堵） */
    @Test
    void chatShouldRejectSessionIdInUserIdentityNamespace() {
        when(sessionUserStore.findUserIdBySession("u-1001")).thenReturn(null);

        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hi", "u-2002", "u-1001", null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertEquals(1, frames.size());
        assertTrue(frames.get(0).data().contains("thread_not_found"),
            "保留命名空间会话必须拒绝: " + frames.get(0).data());
        verify(sessionUserStore, never()).upsert(anyString(), anyString(), anyString());
        verify(turnLeaseStore, never()).tryAcquire(anyString());
    }

    @Test
    void chatShouldAllowOwnerContinueAndNewSession() {
        var sessionId = "alice-own-session";
        when(sessionUserStore.findUserIdBySession(sessionId)).thenReturn("alice");
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-1");
        var end = new AgentEndEvent("reply-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(reactor.core.publisher.Flux.just(end));

        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hi", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        verify(sessionUserStore).upsert(sessionId, "alice", SessionUserStore.PROTOCOL_NATIVE);
    }

    // ===== 单轮停止（POST /threads/{sid}/stop）=====

    @Test
    void stopRequestedShouldEmitCancelledBeforeAgentEndAndSuppressRecoveryMessage() {
        var sessionId = "test-user-stop";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-stop");

        var watcher = mock(io.agentmanager.framework.service.TurnStopWatcher.class);
        when(watcher.isStopRequested(anyString())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(
            controller, "turnStopWatcher", watcher);

        var recovery = io.agentscope.core.message.AssistantMessage.builder()
            .name("agent")
            .textContent("I noticed that you have interrupted me. What can I do for you?")
            .generateReason(io.agentscope.core.message.GenerateReason.INTERRUPTED)
            .build();
        var result = new io.agentscope.core.event.AgentResultEvent(recovery);
        var end = new AgentEndEvent("reply-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) result, (AgentEvent) end));

        var frames = collect(sessionId, "run long task", "alice");

        int cancelledIdx = -1;
        int agentEndIdx = -1;
        for (int i = 0; i < frames.size(); i++) {
            var f = frames.get(i);
            if (f != null && f.contains("\"type\":\"cancelled\"")) cancelledIdx = i;
            if (f != null && f.contains("AGENT_END")) agentEndIdx = i;
        }
        assertTrue(cancelledIdx >= 0, "应发出 cancelled 终态帧: " + frames);
        assertTrue(agentEndIdx > cancelledIdx, "cancelled 必须排在 AGENT_END 之前: " + frames);
        assertTrue(frames.stream().noneMatch(f -> f != null && f.contains("I noticed")),
            "SDK 中断恢复话术不得上屏: " + frames);
        verify(watcher, atLeastOnce()).unregister(eq(sessionId), anyString());
    }

    @Test
    void queuedTurnShouldBeCancellableBeforeLease() {
        var sessionId = "test-user-queued-stop";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn(null);

        var stopService = mock(io.agentmanager.framework.service.TurnStopService.class);
        when(stopService.matches(eq(sessionId), anyString())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(
            controller, "turnStopService", stopService);

        var frames = collect(sessionId, "hello", "alice");

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"cancelled\"")),
            "排队 turn 被停止时直接以 cancelled 帧收流: " + frames);
        assertTrue(frames.stream().noneMatch(f -> f != null && f.contains("\"type\":\"error\"")),
            "停止不是错误: " + frames);
        verify(turnLeaseStore, never()).release(eq(sessionId), anyString());
    }

    @Test
    void queuedStopAtLeaseHandoffShouldCancelTurnBeforeItStarts() {
        // issue #228 竞态重放：停止请求在「排队 loop 末次检查之后～本拍 tryAcquire 得手」
        // 的窗口内到达——watcher 已置排队标记（loop 本拍已过检查点没读到 isStopRequested），
        // 租约交接点原子取回标记 → turn 不得起跑：消费停止行 + 释放刚到手的租约 +
        // cancelled 帧收流（零副作用，不 dispatchStream）。
        var sessionId = "test-user-handoff-stop";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-handoff");

        var watcher = mock(io.agentmanager.framework.service.TurnStopWatcher.class);
        when(watcher.isStopRequested(anyString())).thenReturn(false);
        when(watcher.unregisterRegistrationOnly(anyString())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(
            controller, "turnStopWatcher", watcher);

        var frames = collect(sessionId, "run long task", "alice");

        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"cancelled\"")),
            "交接点取消必须以 cancelled 帧收流: " + frames);
        assertTrue(frames.stream().noneMatch(f -> f != null && f.contains("\"type\":\"error\"")),
            "停止不是错误: " + frames);
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
        verify(turnLeaseStore).release(sessionId, "tok-handoff");
        verify(watcher).unregister(eq(sessionId), anyString());
    }

    // ========== 本轮 skills 列表（session-skill-list-design §6） ==========

    /** 以显式注入服务构建独立控制器（复用 @BeforeEach 的字段 mock） */
    private ChatStreamController controllerWithInjection(SkillInjectionService injection) {
        return new ChatStreamController(chatChannel, runtimeService, turnLeaseStore,
            workspaceInjector, sandboxRuntime, eventBus, eventStore,
            sessionUserStore, workspaceReader, props, injection,
            mock(io.agentmanager.framework.service.FileAssetStore.class), mcpToolRegistrar,
            modelCatalog, sessionTitleService);
    }

    @Test
    void chatWithSkillsShouldPutWhitelistIntoMessageMetadataAndInjection() {
        var sessionId = "test-skills-1";
        var injection = mock(SkillInjectionService.class);
        when(injection.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var ctrl = controllerWithInjection(injection);
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-sk-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-sk-1")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, List.of("a", "b"), null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        var metadata = captor.getValue().messages().get(0).getMetadata();
        assertEquals(List.of("a", "b"), metadata.get("skills"),
            "本轮白名单随用户消息 metadata 下传（中间件读取）");
        verify(injection).injectSkillReferences(eq("hi"), eq("alice"), eq(List.of("a", "b")));
    }

    @Test
    void chatWithEmptySkillsShouldKeepEmptyListInMetadata() {
        var sessionId = "test-skills-2";
        var ctrl = controllerWithInjection(mock(SkillInjectionService.class));
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-sk-2");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-sk-2")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, List.of(), null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        var metadata = captor.getValue().messages().get(0).getMetadata();
        assertTrue(metadata.containsKey("skills"), "显式空列表必须写入（= 无技能，不能退化为缺省）");
        assertTrue(((java.util.List<?>) metadata.get("skills")).isEmpty());
    }

    @Test
    void chatWithoutSkillsShouldNotPutKey() {
        var sessionId = "test-skills-3";
        var ctrl = controllerWithInjection(mock(SkillInjectionService.class));
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-sk-3");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-sk-3")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        assertFalse(captor.getValue().messages().get(0).getMetadata().containsKey("skills"),
            "未传 skills 不写入 metadata（全部技能）");
    }

    // ========== 本轮 tools 列表（session-tool-list-design §2） ==========

    @Test
    void chatWithToolsShouldPutWhitelistIntoMessageMetadata() {
        var sessionId = "test-tools-1";
        var ctrl = controllerWithInjection(mock(SkillInjectionService.class));
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-tw-1");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-tw-1")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, null, List.of("query", "get_order"), null),
            null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        var metadata = captor.getValue().messages().get(0).getMetadata();
        assertEquals(List.of("query", "get_order"), metadata.get("tools"),
            "本轮工具白名单随用户消息 metadata 下传（ToolFilterMiddleware 读取）");
    }

    @Test
    void chatWithEmptyToolsShouldKeepEmptyListInMetadata() {
        var sessionId = "test-tools-2";
        var ctrl = controllerWithInjection(mock(SkillInjectionService.class));
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-tw-2");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-tw-2")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, null, List.of(), null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        var metadata = captor.getValue().messages().get(0).getMetadata();
        assertTrue(metadata.containsKey("tools"), "显式空列表必须写入（= 仅内置，不能退化为缺省）");
        assertTrue(((java.util.List<?>) metadata.get("tools")).isEmpty());
    }

    @Test
    void chatWithoutToolsShouldNotPutKey() {
        var sessionId = "test-tools-3";
        var ctrl = controllerWithInjection(mock(SkillInjectionService.class));
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-tw-3");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-tw-3")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, null, null, null), null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        assertFalse(captor.getValue().messages().get(0).getMetadata().containsKey("tools"),
            "未传 tools 不写入 metadata（全部工具）");
    }

    @Test
    void chatWithToolsAndSkillsShouldCarryBothKeys() {
        var sessionId = "test-tools-4";
        var ctrl = controllerWithInjection(mock(SkillInjectionService.class));
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-tw-4");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-tw-4")));

        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        ctrl.chat(new ChatStreamController.ChatRequest(
                "hi", "alice", sessionId, null, null, List.of("refund"), List.of("query"), null),
            null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        verify(chatChannel).dispatchStream(captor.capture());
        var metadata = captor.getValue().messages().get(0).getMetadata();
        assertEquals(List.of("refund"), metadata.get("skills"));
        assertEquals(List.of("query"), metadata.get("tools"), "skills 与 tools 正交共存");
    }

    @Test
    void sandboxAcquireFailureShouldStillArchiveUserQuestion() {
        var sessionId = "test-sandbox-archive-fail";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-saf-1");
        var store = mock(io.agentmanager.framework.service.SessionMessageStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "sessionMessageStore", store);
        when(runtimeService.channelSlotKey(sessionId)).thenReturn(sessionId + ":gw-x");
        // 沙箱建失败：SDK 在 middleware 链之前 acquire，失败即整流报错
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.error(new IllegalStateException("Lifecycle acquire failed: timeout")));

        collect(sessionId, "沙箱创建失败也要留住这句提问", "alice");

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(store).archiveBatch(eq(sessionId + ":gw-x"), captor.capture());
        var records = (List<io.agentmanager.framework.service.SessionMessageStore.MessageRecord>)
            captor.getValue();
        assertEquals(1, records.size());
        assertEquals("USER", records.get(0).role());
        assertTrue(records.get(0).msgJson().contains("沙箱创建失败也要留住这句提问"),
            "沙箱失败也必须在 history 归档轨留下用户提问");
    }

    @Test
    void archiveDisabledShouldNotArchiveUserQuestionAtEntry() {
        var sessionId = "test-sandbox-archive-off";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-saf-2");
        var store = mock(io.agentmanager.framework.service.SessionMessageStore.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "sessionMessageStore", store);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "historyConfig",
            new io.agentmanager.framework.config.HistoryConfig(8000, false));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-saf-2")));

        collect(sessionId, "归档关闭不应写", "alice");

        verify(store, never()).archiveBatch(anyString(), anyList());
    }

    @Test
    void stageProgressSwitchGatesTagStrippingAndSyntheticFrames() {
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) new TextBlockDeltaEvent("reply-x", "block-x", "<stage>x</stage>"),
                (AgentEvent) new AgentEndEvent("reply-x")));

        var enabledId = "test-stage-progress-on";
        when(turnLeaseStore.tryAcquire(enabledId)).thenReturn("tok-sp-on");
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "stageProgressConfig",
            new io.agentmanager.framework.config.StageProgressConfig(true));
        var enabled = collect(enabledId, "hello", "alice");
        assertTrue(enabled.stream().filter(f -> f != null).noneMatch(f -> f.contains("<stage>")),
            "启用阶段进度时 <stage> 标签不得进入任何帧: " + enabled);
        assertTrue(enabled.stream().anyMatch(f -> f != null && f.contains("\"type\":\"stage_progress\"")
                && f.contains("\"text\":\"x\"")), "启用时应合成阶段帧: " + enabled);
        assertTrue(enabled.stream().anyMatch(f -> f != null && f.contains("\"type\":\"turn_progress_summary\"")),
            "启用时应合成总结帧: " + enabled);

        var disabledId = "test-stage-progress-off";
        when(turnLeaseStore.tryAcquire(disabledId)).thenReturn("tok-sp-off");
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "stageProgressConfig",
            new io.agentmanager.framework.config.StageProgressConfig(false));
        var disabled = collect(disabledId, "hello", "alice");
        assertTrue(disabled.stream().anyMatch(f -> f != null && f.contains("\"delta\":\"<stage>x</stage>\"")),
            "关闭阶段进度后 <stage> 标签必须原样下发: " + disabled);
        assertTrue(disabled.stream().filter(f -> f != null)
                .noneMatch(f -> f.contains("stage_progress") || f.contains("turn_progress_summary")),
            "关闭阶段进度后不得合成阶段/总结帧: " + disabled);
    }

    @Test
    void outputSchemaRejectsInvalidAndPresetTurnConflict() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var badFrames = controller.chat(
            new ChatStreamController.ChatRequest("hi", "alice", "sid-so-bad", null, null, null, null,
                null, null, mapper.readTree("[]")),
            null, null, null)
            .map(org.springframework.http.codec.ServerSentEvent::data)
            .collectList()
            .block();
        assertTrue(badFrames != null && badFrames.stream().anyMatch(f -> f != null && f.contains("invalid_output_schema")));

        var conflictFrames = controller.chat(
            new ChatStreamController.ChatRequest(null, "alice", "sid-so-conf", null, null, null, null,
                new ChatStreamController.ChatRequest.PresetTurn("q", "a"), null,
                mapper.readTree("{\"type\":\"object\"}")),
            null, null, null)
            .map(org.springframework.http.codec.ServerSentEvent::data)
            .collectList()
            .block();
        assertTrue(conflictFrames != null && conflictFrames.stream().anyMatch(f -> f != null && f.contains("preset_turn_conflict")));
    }

    @Test
    void outputSchemaRoutesToHarnessAgentStreamAndEmitsStructuredOutputFrame() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var schema = mapper.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}");
        var sessionId = "test-so-happy";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-so-1");
        var harnessAgent = mock(io.agentscope.harness.agent.HarnessAgent.class);
        when(runtimeService.getAgent(sessionId)).thenReturn(harnessAgent);
        var resultMsg = io.agentscope.core.message.Msg.builder()
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .metadata(Map.of("_structured_output", Map.of("city", "上海")))
            .build();
        when(harnessAgent.stream(anyList(), any(io.agentscope.core.agent.StreamOptions.class),
            eq(schema), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(Flux.just(new io.agentscope.core.agent.Event(
                io.agentscope.core.agent.EventType.AGENT_RESULT, resultMsg, true)));

        var frames = controller.chat(
            new ChatStreamController.ChatRequest("查询上海天气", "alice", sessionId, null, null, null, null,
                null, null, schema),
            null, null, null)
            .map(org.springframework.http.codec.ServerSentEvent::data)
            .collectList()
            .block();

        assertTrue(frames != null && frames.stream().anyMatch(f -> f != null
            && f.contains("\"type\":\"structured_output\"") && f.contains("上海")));
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"TEXT_BLOCK_DELTA\"")));
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"AGENT_END\"")));
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
    }

    @Test
    void outputSchemaTurnEmitsPermissionAskOnlyForAskingToolsAndAlignsRuntimeContext() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var schema = mapper.readTree("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}}}");
        var sessionId = "test-so-ask";
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-so-ask");
        when(runtimeService.channelGatewaySessionId(sessionId)).thenReturn("gw-aabbccddeeff");
        var harnessAgent = mock(io.agentscope.harness.agent.HarnessAgent.class);
        when(runtimeService.getAgent(sessionId)).thenReturn(harnessAgent);

        var allowedCall = new io.agentscope.core.message.ToolUseBlock("tc-ok-1", "safe_read", Map.of("x", 0))
            .withState(io.agentscope.core.message.ToolCallState.ALLOWED);
        var askingCall = new io.agentscope.core.message.ToolUseBlock("tc-ask-1", "dangerous_op", Map.of("x", 1))
            .withState(io.agentscope.core.message.ToolCallState.ASKING);
        var reasoningMsg = io.agentscope.core.message.Msg.builder()
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .content(List.of(allowedCall, askingCall))
            .build();
        var askResultMsg = io.agentscope.core.message.Msg.builder()
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .content(List.of(allowedCall, askingCall))
            .generateReason(io.agentscope.core.message.GenerateReason.PERMISSION_ASKING)
            .build();
        var ctxCaptor = org.mockito.ArgumentCaptor.forClass(io.agentscope.core.agent.RuntimeContext.class);
        when(harnessAgent.stream(anyList(), any(io.agentscope.core.agent.StreamOptions.class),
            eq(schema), ctxCaptor.capture()))
            .thenReturn(Flux.just(
                new io.agentscope.core.agent.Event(io.agentscope.core.agent.EventType.REASONING, reasoningMsg, true),
                new io.agentscope.core.agent.Event(io.agentscope.core.agent.EventType.AGENT_RESULT, askResultMsg, true)));

        var frames = controller.chat(
            new ChatStreamController.ChatRequest("执行高危操作", "alice", sessionId, null, null, null, null,
                null, null, schema),
            null, null, null)
            .map(org.springframework.http.codec.ServerSentEvent::data)
            .collectList()
            .block();

        assertNotNull(frames);
        var askFrames = frames.stream()
            .filter(f -> f != null && f.contains("\"type\":\"permission_ask\""))
            .toList();
        assertEquals(1, askFrames.size());
        assertTrue(askFrames.get(0).contains("dangerous_op"));
        assertFalse(askFrames.get(0).contains("safe_read"));
        assertTrue(frames.stream().noneMatch(f -> f != null && f.contains("\"type\":\"structured_output\"")));
        assertTrue(frames.stream().anyMatch(f -> f != null && f.contains("\"type\":\"AGENT_END\"")));
        verify(runtimeService).storeConfirmContext(eq(sessionId),
            any(io.agentscope.core.event.RequireUserConfirmEvent.class), isNull(), isNull(),
            eq("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}}}"));

        var capturedCtx = ctxCaptor.getValue();
        assertEquals("gw-aabbccddeeff", capturedCtx.getSessionId());
        assertEquals(sessionId, capturedCtx.getUserId());
    }

    @Test
    void quotaPrecheckRejectDoesNotUpsertSessionUser() throws Exception {
        var lifecycle = mock(io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager.class);
        var reject = new io.agentmanager.framework.sandbox.opensandbox.UserQuotaExhaustedException(5, List.of());
        when(lifecycle.precheck("alice", "sess-quota-reject")).thenReturn(reject);
        var field = ChatStreamController.class.getDeclaredField("sandboxLifecycle");
        field.setAccessible(true);
        field.set(controller, lifecycle);

        org.junit.jupiter.api.Assertions.assertThrows(
            io.agentmanager.framework.sandbox.opensandbox.UserQuotaExhaustedException.class,
            () -> controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", "sess-quota-reject",
                    null, null, null, null, null, null, null, null),
                null, null, null));

        verify(sessionUserStore, never()).upsert(anyString(), anyString(), anyString());
    }

    @Test
    void chatShouldRegisterConnectorsAndAttachMetadata() {
        var sessionId = "test-user-connectors";
        var connectorService = mock(DynamicConnectorService.class);
        var specs = List.of(new ConnectorSpec("jira", "1.2.0"));
        var material = new ConnectorMaterial(
            new ConnectorDefinition("jira", "1.2.0", "sha", List.of()), Map.of());
        when(connectorService.resolve(specs)).thenReturn(List.of(material));
        org.springframework.test.util.ReflectionTestUtils.setField(
            controller, "dynamicConnectorService", connectorService);
        when(turnLeaseStore.tryAcquire(sessionId)).thenReturn("tok-conn");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("reply-conn")));

        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", sessionId, null, null,
                    null, null, null, null, null, specs),
                null, null, null)
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        var captor = org.mockito.ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertEquals(specs, captor.getValue().messages().get(0).getMetadata()
            .get(ConnectorToolFilterMiddleware.METADATA_CONNECTORS_KEY));
        verify(connectorService).resolve(specs);
        verify(connectorService).ensureRegistered(any(), eq(List.of(material)));
    }

    @Test
    void chatShouldRejectInvalidConnectorsBeforeDispatch() {
        var frames = controller.chat(
                new ChatStreamController.ChatRequest("hello", "alice", "test-bad-connectors", null, null,
                    null, null, null, null, null, List.of(new ConnectorSpec("Bad Key", "1.2.0"))),
                null, null, null)
            .collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null
            && f.data().contains("invalid_connectors: connectorKey 不合法")));
        verify(chatChannel, never()).dispatchStream(any(InboundMessage.class));
    }

}
