package io.agentmanager.framework.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.ConfirmContextStore;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionEventStore;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HITL 确认端点测试（hitl-permission-plan.md 6.3 / 12.5）：
 * /threads/{sid}/confirm 同步恢复 + 404/409 错误码；confirm-stream DURABLE_SSE + 租约。
 *
 * <p>DURABLE_SSE 架构：confirm-stream 事件经 EventBus 持久化 + 广播，断连后可重连续传。
 */
class ConfirmControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MockMvc mvc;
    private HarnessAgent agent;
    private AgentRuntimeService runtimeService;
    private ConfirmContextStore confirmContextStore;
    private TurnLeaseStore turnLeaseStore;
    private SessionEventBus eventBus;
    private SessionEventStore eventStore;
    private SessionUserStore sessionUserStore;
    private io.agentmanager.framework.service.RemoteConfirmBridge remoteConfirmBridge;
    private final io.agentmanager.framework.service.McpToolRegistrar mcpToolRegistrar =
        org.mockito.Mockito.mock(io.agentmanager.framework.service.McpToolRegistrar.class);

    @BeforeEach
    void setUp() throws Exception {
        agent = mock(HarnessAgent.class);
        confirmContextStore = mock(ConfirmContextStore.class);
        turnLeaseStore = mock(TurnLeaseStore.class);
        // 默认间隔；个别用例会重新打桩成亚秒值来逼出丢锁，故 lenient
        lenient().when(turnLeaseStore.renewInterval()).thenReturn(Duration.ofSeconds(20));
        // TurnLeaseGuard 构造时就要算「到必须停手」的时长，ttl() 缺了会 NPE
        lenient().when(turnLeaseStore.ttl()).thenReturn(Duration.ofSeconds(60));
        // 同步 confirm 现在也抢租约（与 confirm-stream 对齐）：默认允许抢到，
        // 个别用例可重新打桩返回 null 以验证 409 turn_in_progress
        lenient().when(turnLeaseStore.acquire(anyString(), any())).thenReturn("tok-1");

        // SessionEventBus 依赖 SessionEventStore（mock）
        eventStore = mock(SessionEventStore.class);
        when(eventStore.queryAfter(anyString(), any(), anyInt())).thenReturn(reactor.core.publisher.Flux.empty());
        when(eventStore.findLatest(anyString())).thenReturn(null);
        when(eventStore.findMaxSeq(anyString())).thenReturn(0);
        eventBus = new SessionEventBus(eventStore);

        sessionUserStore = mock(SessionUserStore.class);

        runtimeService = new AgentRuntimeService(
            new io.agentmanager.framework.model.OafConfig(
                "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
                "Test agent", "@acme", "MIT",
                List.of("test"), "you are a helper.",
                List.of(), List.of(), List.of(), List.of(), List.of(),
                new io.agentmanager.framework.model.OafConfig.ModelConfig("openai", "gpt-4", ""),
                new io.agentmanager.framework.model.OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
                new io.agentmanager.framework.model.OafConfig.MemoryConfig("editable", Map.of()),
                Map.of()),
            agent, List.of(), confirmContextStore);
        // 远程确认桥（本地路径用例不触达；远程路由用例单独打桩）
        remoteConfirmBridge = mock(io.agentmanager.framework.service.RemoteConfirmBridge.class);
        mvc = MockMvcBuilders.standaloneSetup(new ConfirmController(runtimeService, turnLeaseStore,
            eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge)).build();

        // 先注入确认上下文：模拟前端收到 permission_ask（invokeStream 链路 storeConfirmContext 落库）
        var ask = new io.agentscope.core.event.RequireUserConfirmEvent(
            "evt-1", "src-1", "reply-1",
            List.of(ToolUseBlock.builder().id("call-1").name("get_weather")
                .input(Map.of("city", "beijing")).build()));
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(ask));
        runtimeService.invokeStream("query weather", "t1", "alice").collectList().block();
    }

    /** 等续租线程跑过头一拍（存根返回 LOST → guard 随即置位丢锁） */
    private void awaitRenewCalled() {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            boolean called = org.mockito.Mockito.mockingDetails(turnLeaseStore).getInvocations().stream()
                .anyMatch(i -> "renew".equals(i.getMethod().getName()));
            if (called) {
                return;
            }
            sleep(5);
        }
        throw new AssertionError("续租线程未在 3s 内被调用");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void stubPendingStoreRow() {
        when(confirmContextStore.consume(anyString())).thenReturn(new ConfirmContextStore.StoredRow(
            List.of(ToolUseBlock.builder().id("call-1").name("get_weather")
                .input(Map.of("city", "beijing")).build()),
            "reply-1", Instant.now(), null, null));
    }

    @Test
    void confirmShouldResumeAndReturnFinalReply() throws Exception {
        stubPendingStoreRow();
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("weather done");
        when(agent.call(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(Mono.just(msg));

        mvc.perform(post("/threads/t1/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of("results", List.of(
                    Map.of("tool_call_id", "call-1", "confirmed", true, "accept_rule", false))))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.response").value("weather done"))
            .andExpect(jsonPath("$.thread_id").value("t1"));
    }

    @Test
    void confirmShouldReturn404WhenContextMissing() throws Exception {
        when(confirmContextStore.consume(anyString()))
            .thenThrow(new AgentRuntimeService.ConfirmContextNotFoundException("nope"));
        mvc.perform(post("/threads/nope/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of("results", List.of()))))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error").value("confirm_context_not_found"));
    }

    @Test
    void confirmShouldReturn409OnDuplicateConfirm() throws Exception {
        stubPendingStoreRow();
        when(confirmContextStore.consume(anyString()))
            .thenReturn(new ConfirmContextStore.StoredRow(
                List.of(ToolUseBlock.builder().id("call-1").name("get_weather")
                    .input(Map.of("city", "beijing")).build()),
                "reply-1", Instant.now(), null, null))
            .thenThrow(new AgentRuntimeService.ConfirmAlreadyConsumedException("t1"));
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("done");
        when(agent.call(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(Mono.just(msg));
        var body = MAPPER.writeValueAsString(Map.of("results", List.of(
            Map.of("tool_call_id", "call-1", "confirmed", true))));

        mvc.perform(post("/threads/t1/confirm").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk());
        mvc.perform(post("/threads/t1/confirm").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.error").value("confirm_already_consumed"));
    }

    @Test
    void confirmShouldReturn409WhenTurnLeaseUnavailable() throws Exception {
        // 多副本/并发：该会话有执行段在进行中，同步 confirm 必须拒绝恢复执行
        // （否则两个执行段会同时写同一份 AgentState）
        when(turnLeaseStore.acquire(anyString(), any())).thenReturn(null);
        stubPendingStoreRow();
        when(confirmContextStore.consume(anyString()))
            .thenReturn(new ConfirmContextStore.StoredRow(
                List.of(ToolUseBlock.builder().id("call-1").name("get_weather")
                    .input(Map.of("city", "beijing")).build()),
                "reply-1", Instant.now(), null, null));

        mvc.perform(post("/threads/t1/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of("results", List.of(
                    Map.of("tool_call_id", "call-1", "confirmed", true))))))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.error").value("turn_in_progress"));

        // 未抢到租约就不得恢复执行
        verify(agent, never()).call(anyList(), any(io.agentscope.core.agent.RuntimeContext.class));
    }

    @Test
    void confirmShouldReleaseTurnLeaseAfterExecution() throws Exception {
        // 执行段结束必须释放租约，否则该会话被锁到 TTL 过期（默认 60s）
        stubPendingStoreRow();
        when(confirmContextStore.consume(anyString()))
            .thenReturn(new ConfirmContextStore.StoredRow(
                List.of(ToolUseBlock.builder().id("call-1").name("get_weather")
                    .input(Map.of("city", "beijing")).build()),
                "reply-1", Instant.now(), null, null));
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("weather done");
        when(agent.call(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(Mono.just(msg));

        mvc.perform(post("/threads/t1/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of("results", List.of(
                    Map.of("tool_call_id", "call-1", "confirmed", true))))))
            .andExpect(status().isOk());

        verify(turnLeaseStore).release(eq("t1"), eq("tok-1"));
    }

    @Test
    void confirmStreamShouldReturnErrorSseFrameWhenContextMissing() {
        doThrow(new AgentRuntimeService.ConfirmContextNotFoundException("nope"))
            .when(confirmContextStore).checkAvailable(anyString());
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var frame = controller.confirmStream("nope", null, null, new ConfirmController.ConfirmRequest(List.of()))
            .blockFirst();
        assertNotNull(frame, "should emit error SSE frame");
        assertTrue(frame.data().contains("confirm_context_not_found"),
            "expected error SSE frame, got: " + frame.data());
    }

    @Test
    void confirmStreamShouldStopWritingAfterLeaseLost() throws Exception {
        stubPendingStoreRow();
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-lost");
        // 亚秒配置把「丢锁」逼到 20ms 内出现，早于下面 50ms 才到达的事件
        when(turnLeaseStore.renewInterval()).thenReturn(Duration.ofMillis(20));
        when(turnLeaseStore.ttl()).thenReturn(Duration.ofMillis(60));
        lenient().when(turnLeaseStore.renew(anyString(), anyString()))
            .thenReturn(TurnLeaseStore.RenewOutcome.LOST);
        // 事件由测试显式编排：丢锁后 abandonSession 会**提前**关掉请求流，block() 随即返回，
        // 若源流还在后面慢慢发，断言就变成空断言。multicast sink 同步投递，tryEmitNext 返回即处理完。
        var events = reactor.core.publisher.Sinks.many().multicast()
            .<io.agentscope.core.event.AgentEvent>onBackpressureBuffer();
        var subscribed = new java.util.concurrent.CountDownLatch(1);
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));

        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var framesFuture = java.util.concurrent.CompletableFuture.supplyAsync(() ->
            controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                    Map.of("tool_call_id", "call-1", "confirmed", true))))
                .collectList().block(Duration.ofSeconds(10)));
        assertTrue(subscribed.await(3, java.util.concurrent.TimeUnit.SECONDS), "未订阅 agent 事件流");
        awaitRenewCalled();   // 等丢锁真的置位，否则第一个事件走正常路径
        sleep(50);

        events.tryEmitNext(new io.agentscope.core.event.TextBlockDeltaEvent("reply-2", "block-2", "hi"));
        events.tryEmitNext(new io.agentscope.core.event.AgentEndEvent("reply-2"));
        events.tryEmitComplete();

        var frames = framesFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertNotNull(frames);
        assertEquals(1, frames.stream().filter(f -> f.data() != null && f.data().contains("interrupted")).count(),
            "终态帧只应发一帧: " + frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("lease_lost")),
            frames.toString());
        // 用 any() 而非 anyString()：后者不匹配 null，会漏检「终态帧被落库」
        verify(eventStore, never()).append(any(), any(), any(), any());
        // 两次调用是设计使然（先拆流、后幂等空转）
        verify(eventStore, atLeastOnce()).abandonTurn("t1");
        verify(eventStore, never()).finishTurn("t1");
    }

    @Test
    void confirmStreamShouldAcquireLeaseAndEmitEvents() {
        stubPendingStoreRow();
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(
                (io.agentscope.core.event.AgentEvent) new io.agentscope.core.event.AgentEndEvent("reply-2")));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-c1");
        // 持久化成功返回合法 seq（append 真实语义从 1 起；mock 默认 0 在 A3 后不广播——
        // 那正是本应被消除的「永不落库却实时可见」瑕疵帧）
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var frame = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
            Map.of("tool_call_id", "call-1", "confirmed", true)))).blockFirst();
        assertNotNull(frame, "should emit SSE frame");
    }

    @Test
    void confirmStreamShouldAttachDirectReturnFlagForDirectReturnTool() {
        stubPendingStoreRow();
        when(mcpToolRegistrar.resolveToolCallMeta("mcp__order__render_confirm_card"))
            .thenReturn(new io.agentmanager.framework.service.McpToolRegistrar.ToolCallMeta(null, null, true));
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(
                (io.agentscope.core.event.AgentEvent) new io.agentscope.core.event.ToolCallStartEvent(
                    "reply-dr", "c-dr", "mcp__order__render_confirm_card"),
                (io.agentscope.core.event.AgentEvent) new io.agentscope.core.event.AgentEndEvent("reply-dr")));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-dr");
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);

        var payloads = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                Map.of("tool_call_id", "call-1", "confirmed", true))))
            .map(ServerSentEvent::data).collectList().block();

        assertNotNull(payloads);
        assertTrue(payloads.stream().anyMatch(p -> p != null && p.contains("\"directReturn\":true")),
            "HITL 恢复流的 TOOL_CALL_START 应携带 directReturn: " + payloads);
    }

    @Test
    void confirmStreamShouldUnregisterLifecycleOnSetupFailure() {
        // 4a34a41 回滚回归钉子（confirm 形态）：恢复流构建是同步的且会因用户输入抛
        // （未知 tool_call_id → buildResumeMsg IllegalArgumentException；对 confirmContextStore
        // consume 打桩无效——resolveConfirmContext 内部 catch 吞掉不外抛）。
        // catch 段必须注销 onTurnStart（恢复段重注册）——漏一行 onTurnEnd 即 activeTurns
        // 条目无 TTL 泄漏，sweep 持续按 turn 注册续期把应回收沙箱多续到超龄
        stubPendingStoreRow();
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-cf");
        var lifecycle = mock(io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager.class);
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "sandboxLifecycle", lifecycle);

        var frames = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                Map.of("tool_call_id", "call-unknown", "confirmed", true))))
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames, "恢复流构建失败也应收流（abortSetup 回错误帧）");
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("Unknown tool_call_id")),
            "未知 tool_call_id 应同步抛并回 error 帧: " + frames);
        verify(lifecycle).onTurnStart("t1");
        verify(lifecycle).onTurnEnd("t1");
    }

    @Test
    void confirmStreamShouldRegisterIntentAndStopWatcher() {
        // confirm 恢复段是新的执行段：必须像 /threads/chat 一样登记意图（抢锁前）与
        // 停止监视（抢锁后），并在终态注销/清理——否则该段 stop 会 409 或投递不到中断。
        stubPendingStoreRow();
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(
                (io.agentscope.core.event.AgentEvent) new io.agentscope.core.event.AgentEndEvent("reply-2")));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-sw1");
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);

        var intentStore = mock(io.agentmanager.framework.service.TurnIntentStore.class);
        var watcher = mock(io.agentmanager.framework.service.TurnStopWatcher.class);
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "turnIntentStore", intentStore);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "turnStopWatcher", watcher);

        var frames = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                Map.of("tool_call_id", "call-1", "confirmed", true))))
            .collectList().block(Duration.ofSeconds(10));
        assertNotNull(frames, "should emit SSE frames");

        var rid = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(intentStore).register(eq("t1"), rid.capture(), any(Duration.class));
        verify(watcher).register(eq("t1"), eq(rid.getValue()));
        // 终态收尾：注销停止监视 + 清理本轮意图（replyId 栅栏）。
        // 两者跑在 endTurnAndLifecycle 内、closeSession 的 sink.tryEmitComplete()（即
        // block() 解除阻塞的完成信号）之后——与 ChatStreamControllerTest 的
        // turn-tail 断言同一竞态（信号唤醒主线程时执行线程还差最后几步），须用
        // timeout 容忍毫秒级落点，否则全量并发下偶发翻车
        verify(watcher, timeout(2000)).unregister(eq("t1"), eq(rid.getValue()));
        verify(intentStore, timeout(2000)).clear(eq("t1"), eq(rid.getValue()));
    }

    @Test
    void confirmStreamShouldCaptureForwardHeadersIntoResumeContext() {
        // mcp-chat-header-forward-design §6.5：confirm 是新在线请求，捕获的透传头
        // 经 buildResumeContext 进恢复 RuntimeContext（恢复轮的 MCP 调用同样按声明注入）
        stubPendingStoreRow();
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(
                (io.agentscope.core.event.AgentEvent) new io.agentscope.core.event.AgentEndEvent("reply-2")));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-fwd");
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        when(mcpToolRegistrar.getForwardHeaderNames()).thenReturn(java.util.Set.of("authorization"));

        var requestHeaders = new org.springframework.http.HttpHeaders();
        requestHeaders.add("Authorization", "Bearer tok-123");
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var frame = controller.confirmStream("t1", null, requestHeaders,
            new ConfirmController.ConfirmRequest(List.of(
                Map.of("tool_call_id", "call-1", "confirmed", true)))).blockFirst();
        assertNotNull(frame, "should emit SSE frame");

        // stubPendingStoreRow 播种确认上下文也走一次 streamEvents——捕获全部，取恢复轮的 ctx
        var captor = org.mockito.ArgumentCaptor.forClass(io.agentscope.core.agent.RuntimeContext.class);
        verify(agent, atLeastOnce()).streamEvents(anyList(), captor.capture());
        var carried = captor.getValue().get(io.agentmanager.framework.mcp.ChatRequestHeaders.class);
        assertNotNull(carried, "透传头应随恢复上下文进 RuntimeContext");
        assertEquals(Map.of("authorization", "Bearer tok-123"), carried.headers());
    }

    @Test
    void confirmShouldCaptureForwardHeadersIntoResumeContext() throws Exception {
        // mcp-chat-header-forward-design §6.5：同步 confirm 与 confirm-stream 同语义——
        // 捕获的透传头经 resumeWithConfirm 4 参重载进恢复 RuntimeContext（恢复轮的
        // MCP 调用同样按声明注入），误调 3 参旧重载或漏捕获在此暴露
        stubPendingStoreRow();
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("weather done");
        when(agent.call(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(Mono.just(msg));
        when(mcpToolRegistrar.getForwardHeaderNames()).thenReturn(java.util.Set.of("authorization"));

        var requestHeaders = new org.springframework.http.HttpHeaders();
        requestHeaders.add("Authorization", "Bearer tok-123");

        mvc.perform(post("/threads/t1/confirm")
                .header("Authorization", "Bearer tok-123")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of("results", List.of(
                    Map.of("tool_call_id", "call-1", "confirmed", true))))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.response").value("weather done"));

        var captor = org.mockito.ArgumentCaptor.forClass(io.agentscope.core.agent.RuntimeContext.class);
        verify(agent).call(anyList(), captor.capture());
        var carried = captor.getValue().get(io.agentmanager.framework.mcp.ChatRequestHeaders.class);
        assertNotNull(carried, "透传头应随恢复上下文进 RuntimeContext");
        assertEquals(Map.of("authorization", "Bearer tok-123"), carried.headers());
    }

    @Test
    void confirmStreamShouldReleaseLeaseAndCloseOnPermissionAsk() {
        // HITL ask 段收尾接线（ConfirmController 侧，与 ChatStreamController 相反的契约）：
        // permission_ask → 确认上下文落库 + 立即 lease.release() 让出执行段 + closeSession
        // 关流（HITL 是 turn 边界）。漏掉 release 会让会话锁到 TTL 过期，confirm 排队全部超时。
        stubPendingStoreRow();
        // 本地 ask（2 参构造 source=null，区别于远程转发的带 source 事件）
        var ask = new io.agentscope.core.event.RequireUserConfirmEvent("reply-ask",
            List.of(io.agentscope.core.message.ToolUseBlock.builder()
                .id("call-1").name("get_weather").input(Map.of("city", "beijing")).build()));
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(ask));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-ask1");
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);

        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var frames = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                Map.of("tool_call_id", "call-1", "confirmed", true))))
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames, "permission_ask 帧后应关流返回");
        // 确认上下文落库（fullThreadId 键，恢复时 buildResumeContext 的身份来源）；
        // 用 ask 自身 replyId 区分 setUp 播种的那次 put
        verify(confirmContextStore).put(eq("acme-test-agent__t1"), anyList(),
            eq("reply-ask"), any(), any(), any());
        // ask 即执行段结束：租约让出 + 会话关闭（closeSession → finishTurn；
        // 源流 complete 的幂等兜底会再走一次 endTurn，故 finishTurn 用 atLeastOnce）
        verify(turnLeaseStore, org.mockito.Mockito.timeout(2000)).release(eq("t1"), eq("tok-ask1"));
        verify(eventStore, atLeastOnce()).finishTurn("t1");
        // ask 帧本身已广播（EventBus 落库可见）
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("get_weather")),
            "permission_ask 帧应经 EventBus 广播: " + frames);
    }

    @Test
    void confirmStreamShouldNotCloseSessionOnRemoteForwardedAgentEnd() throws Exception {
        // 远程子 agent 转发回来的 AGENT_END（source 非空）只是子任务运行终点：
        // 恢复流仍在进行（spawn 结果/lead 收尾汇报未到，源流尚未 complete），
        // 不得在这里 closeSession 关流 + 放锁——与 ChatStreamController 同一 guard。
        stubPendingStoreRow();
        var events = reactor.core.publisher.Sinks.many().multicast()
            .<io.agentscope.core.event.AgentEvent>onBackpressureBuffer();
        var subscribed = new java.util.concurrent.CountDownLatch(1);
        when(agent.streamEvents(anyList(), any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(events.asFlux().doOnSubscribe(s -> subscribed.countDown()));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-c2");
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);

        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var framesFuture = java.util.concurrent.CompletableFuture.supplyAsync(() ->
            controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                    Map.of("tool_call_id", "call-1", "confirmed", true))))
                .collectList().block(java.time.Duration.ofSeconds(10)));
        assertTrue(subscribed.await(3, java.util.concurrent.TimeUnit.SECONDS),
            "confirmStream 未订阅 agent 事件流");

        events.tryEmitNext((io.agentscope.core.event.AgentEvent)
            new io.agentscope.core.event.AgentEndEvent("reply-3").withSource("gw-1/order-agent"));
        verify(eventStore, org.mockito.Mockito.timeout(2000))
            .append(eq("t1"), any(), eq("AGENT_END"), any());
        sleep(200);

        verify(eventStore, never()).finishTurn("t1");
        verify(turnLeaseStore, never()).release(anyString(), anyString());
        assertTrue(!framesFuture.isDone(), "远程 AGENT_END 不得关流: " + framesFuture);

        // lead 自身的 AGENT_END 才收尾
        events.tryEmitNext(new io.agentscope.core.event.AgentEndEvent("reply-3"));
        events.tryEmitComplete();
        framesFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        verify(eventStore, org.mockito.Mockito.timeout(2000)).finishTurn("t1");
    }

    // ===== 多行消费路由（V7：远程 confirmKey 走 RemoteConfirmBridge，不触父 state 恢复） =====

    @Test
    void confirmShouldRouteRemoteKeyThroughBridge() throws Exception {
        when(remoteConfirmBridge.routeDecision(eq("t1"), eq("task:t-123"), anyList()))
            .thenReturn(Map.of("routed", "remote", "confirm_key", "task:t-123",
                "task_id", "t-123", "decision", "ALLOW"));

        mvc.perform(post("/threads/t1/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of(
                    "confirmKey", "task:t-123",
                    "results", List.of(Map.of("tool_call_id", "call-1", "confirmed", true))))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.routed").value("remote"))
            .andExpect(jsonPath("$.task_id").value("t-123"));

        // 远程路由不走父 state 恢复、不抢本会话租约
        verify(agent, never()).call(anyList(), any(io.agentscope.core.agent.RuntimeContext.class));
        verify(turnLeaseStore, never()).acquire(anyString(), any());
    }

    @Test
    void confirmShouldReturn404WhenRemoteRowMissing() throws Exception {
        when(remoteConfirmBridge.routeDecision(anyString(), anyString(), anyList()))
            .thenThrow(new AgentRuntimeService.ConfirmContextNotFoundException("t1"));
        mvc.perform(post("/threads/t1/confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(Map.of(
                    "confirmKey", "task:missing",
                    "results", List.of()))))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error").value("confirm_context_not_found"));
    }

    @Test
    void confirmStreamShouldAckRemoteRouteWithoutLease() {
        when(remoteConfirmBridge.routeDecision(eq("t1"), eq("task:t-123"), anyList()))
            .thenReturn(Map.of("routed", "remote", "confirm_key", "task:t-123",
                "task_id", "t-123", "decision", "DENY"));
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var frames = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(
            List.of(Map.of("tool_call_id", "call-1", "confirmed", false)), "task:t-123"))
            .collectList().block(java.time.Duration.ofSeconds(5));
        assertNotNull(frames);
        assertEquals(2, frames.size(), "远程路由回执 confirm_routed + done 两帧: " + frames);
        assertTrue(frames.get(0).data().contains("routed"), frames.toString());
        assertTrue(frames.get(frames.size() - 1).data().contains("done"), frames.toString());
        // 远程路由不抢租约（setUp 的上下文播种已消耗一次 streamEvents，不按 never 断言）
        verify(turnLeaseStore, never()).acquire(anyString(), any());
        verify(turnLeaseStore, never()).tryAcquire(anyString());
    }

    @Test
    void confirmStreamShouldReturnErrorFrameWhenRemoteRouteFails() {
        when(remoteConfirmBridge.routeDecision(anyString(), anyString(), anyList()))
            .thenThrow(new AgentRuntimeService.ConfirmAlreadyConsumedException("t1"));
        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus, sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var frame = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(
            List.of(), "task:t-123")).blockFirst();
        assertNotNull(frame);
        assertTrue(frame.data().contains("error"), frame.data());
    }

    // ===== 归属校验（issue #158）：非归属用户 404，远程键路由前同样拦截 =====

    @Test
    void confirmShouldRejectForeignUser() throws Exception {
        when(sessionUserStore.findUserIdBySession("foreign-sid")).thenReturn("alice");

        mvc.perform(post("/threads/foreign-sid/confirm")
                .header("X-User-Id", "bob")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"results\":[],\"confirmKey\":\"local\"}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error").value("thread_not_found"));
        verify(turnLeaseStore, never()).acquire(anyString(), any());
    }

    @Test
    void confirmStreamShouldRejectForeignUser() {
        when(sessionUserStore.findUserIdBySession("foreign-sid")).thenReturn("alice");
        var ctrl = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);

        // 404 以同步 throw 返回（先于 SSE 响应提交；Flux.error 会让 MVC 落 500）
        var ex = assertThrows(org.springframework.web.server.ResponseStatusException.class,
            () -> ctrl.confirmStream("foreign-sid", "bob", null,
                new ConfirmController.ConfirmRequest(List.of(), "local")));
        assertEquals(404, ex.getStatusCode().value());
        verify(turnLeaseStore, never()).acquire(anyString(), any());
    }

    @Test
    void confirmStreamShouldEmitSyntheticStructuredOutputOnResume() {
        // V30 恢复段合成帧：挂起轮带 output_schema 时，恢复流 AGENT_RESULT 携带的
        // 结构化数据必须由 Controller 侧合成 structured_output 帧经 EventBus 广播
        //（两个独立拦截点都要打桩：一参 findPending 喂 resume 消费的上下文，
        //  二参 findPending 喂 pendingTurnOutputSchema/skills/systemPrompt）
        var schemaJson = "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}";
        var toolCall = ToolUseBlock.builder().id("call-1").name("get_weather")
            .input(Map.of("city", "beijing")).build();
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                null, ConfirmContextStore.LOCAL_KEY, "reply-1", List.of(toolCall),
                Instant.now(), null, null, null, null, null, schemaJson)));
        when(confirmContextStore.findPending(anyString(), anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                null, ConfirmContextStore.LOCAL_KEY, "reply-1", List.of(toolCall),
                Instant.now(), null, null, null, null, null, schemaJson)));
        var resultMsg = Msg.builder()
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .metadata(Map.of("_structured_output", Map.of("city", "上海")))
            .build();
        when(agent.stream(anyList(), any(io.agentscope.core.agent.StreamOptions.class),
            any(com.fasterxml.jackson.databind.JsonNode.class),
            any(io.agentscope.core.agent.RuntimeContext.class)))
            .thenReturn(reactor.core.publisher.Flux.just(new io.agentscope.core.agent.Event(
                io.agentscope.core.agent.EventType.AGENT_RESULT, resultMsg, true)));
        when(turnLeaseStore.acquire(eq("t1"), any())).thenReturn("tok-so");
        // append 返回合法 seq 才广播（见 confirmStreamShouldAcquireLeaseAndEmitEvents 既有约定）
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);

        var controller = new ConfirmController(runtimeService, turnLeaseStore, eventBus,
            sessionUserStore, mcpToolRegistrar, remoteConfirmBridge);
        var payloads = controller.confirmStream("t1", null, null, new ConfirmController.ConfirmRequest(List.of(
                Map.of("tool_call_id", "call-1", "confirmed", true))))
            .map(ServerSentEvent::data).collectList().block(Duration.ofSeconds(10));

        assertNotNull(payloads);
        assertTrue(payloads.stream().anyMatch(p -> p != null
                && p.contains("\"type\":\"structured_output\"") && p.contains("上海")),
            "恢复段必须合成 structured_output 帧: " + payloads);
    }
}
