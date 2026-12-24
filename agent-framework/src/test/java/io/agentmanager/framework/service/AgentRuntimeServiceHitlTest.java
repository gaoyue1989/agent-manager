package io.agentmanager.framework.service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.agentmanager.framework.model.OafConfig;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * AgentRuntimeService HITL 测试：permission_ask 事件转发 + 确认上下文落库 + resumeWithConfirm 恢复。
 * 覆盖 hitl-permission-plan.md 6.2.1 / 6.3.1 / 12.5（无状态架构：确认上下文经 ConfirmContextStore
 * 落库跨副本可见，不再有进程内缓存/事件总线）。
 */
class AgentRuntimeServiceHitlTest {

    private HarnessAgent agent;
    private AgentRuntimeService service;
    private ConfirmContextStore confirmContextStore;

    private static final String SID = "t1";

    @BeforeEach
    void setUp() {
        agent = mock(HarnessAgent.class);
        confirmContextStore = mock(ConfirmContextStore.class);
        var config = new OafConfig(
            "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
            "Test agent", "@acme", "MIT",
            List.of("test"), "you are a helper.",
            List.of(), List.of(), List.of(), List.of(), List.of(),
            new OafConfig.ModelConfig("openai", "gpt-4", ""),
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            new OafConfig.MemoryConfig("editable", Map.of()),
            Map.of()
        );
        service = new AgentRuntimeService(config, agent, List.of(), confirmContextStore);
    }

    private ToolUseBlock toolUseBlock(String id) {
        return ToolUseBlock.builder().id(id).name("get_weather")
            .input(Map.of("city", "beijing")).build();
    }

    private RequireUserConfirmEvent askEvent(String replyId, ToolUseBlock... calls) {
        return new RequireUserConfirmEvent("evt-1", "source-1", replyId, List.of(calls));
    }

    /** 模拟 agent 发出 RequireUserConfirmEvent（invokeStream 链路），并收集事件帧 */
    private List<Map<String, Object>> emitAskThenCollect() {
        var ask = askEvent("reply-1", toolUseBlock("call-1"));
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.just(ask));
        return service.invokeStream("query weather", SID, "alice").collectList().block();
    }

    /** 构造 store 回读行（模拟 DB 已存该 session 的确认上下文） */
    private ConfirmContextStore.StoredRow stubStoreRow() {
        return stubStoreRow(null);
    }

    /** 构造带本轮 skills 白名单的 store 回读行（issue #264） */
    private ConfirmContextStore.StoredRow stubStoreRow(List<String> skills) {
        var row = new ConfirmContextStore.StoredRow(
            List.of(toolUseBlock("call-1")), "reply-1", Instant.now(), null, null, skills);
        when(confirmContextStore.consume(anyString())).thenReturn(row);
        return row;
    }

    // ---------- 6.2.1 invokeStream permission_ask ----------

    @Test
    void invokeStreamShouldEmitPermissionAskWithToolCalls() {
        var events = emitAskThenCollect();

        assertNotNull(events);
        var ask = events.stream().filter(e -> "permission_ask".equals(e.get("type")))
            .findFirst().orElse(null);
        assertNotNull(ask, "should emit permission_ask frame");
        assertEquals("reply-1", ask.get("reply_id"));
        assertEquals("t1", ask.get("task_id"));
        @SuppressWarnings("unchecked")
        var calls = (List<Map<String, Object>>) ask.get("tool_calls");
        assertEquals(1, calls.size());
        assertEquals("call-1", calls.get(0).get("tool_call_id"));
        assertEquals("get_weather", calls.get(0).get("name"));
        assertNotNull(calls.get(0).get("input"));
    }

    // ---------- 6.3.1 确认上下文落库 ----------

    @Test
    void confirmContextShouldBePersistedByAsk() {
        emitAskThenCollect();
        // 落库校验：storeConfirmContext → confirmContextStore.put（session 带 tenant 前缀）
        verify(confirmContextStore).put(eq("acme-test-agent__t1"), anyList(), anyString(), any(), any(), any());
    }

    @Test
    void checkConfirmAvailableShouldFailWhenNoStoredRow() {
        // 无存储行：store 抛 NotFound（mock 需显式 stub，因为 void 默认不抛）
        doThrow(new AgentRuntimeService.ConfirmContextNotFoundException(SID))
            .when(confirmContextStore).checkAvailable(anyString());
        assertThrows(AgentRuntimeService.ConfirmContextNotFoundException.class,
            () -> service.checkConfirmAvailable(SID));
    }

    @Test
    void consumeConfirmContextShouldBeCasConsuming() {
        stubStoreRow();
        var sessionId = "acme-test-agent__" + SID;
        var first = service.consumeConfirmContext(sessionId);
        assertEquals(1, first.toolCalls().size());
    }

    @Test
    void checkConfirmAvailableShouldFailWhenStoreRejects() {
        doThrow(new AgentRuntimeService.ConfirmContextNotFoundException(SID))
            .when(confirmContextStore).checkAvailable(anyString());
        assertThrows(AgentRuntimeService.ConfirmContextNotFoundException.class,
            () -> service.checkConfirmAvailable(SID));
    }

    // ---------- 6.3.1b resume 透传头随行（mcp-chat-header-forward-design §6.5）----------

    @Test
    void resumeWithConfirmEventsShouldCarryForwardHeadersInRuntimeContext() {
        stubStoreRow();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.empty());

        var forwardHeaders = new io.agentmanager.framework.mcp.ChatRequestHeaders(
            Map.of("authorization", "Bearer r-1"));
        service.resumeWithConfirmEvents(SID, null,
            List.of(Map.of("tool_call_id", "call-1", "confirmed", true)), forwardHeaders)
            .collectList().block();

        var captor = org.mockito.ArgumentCaptor.forClass(RuntimeContext.class);
        verify(agent).streamEvents(anyList(), captor.capture());
        var carried = captor.getValue().get(io.agentmanager.framework.mcp.ChatRequestHeaders.class);
        assertNotNull(carried, "透传头应随恢复上下文进 RuntimeContext");
        assertEquals(Map.of("authorization", "Bearer r-1"), carried.headers());
    }

    @Test
    void resumeWithConfirmEventsShouldNotCarryHeadersWhenNull() {
        // null（A2A 等无透传链路）：ctx 无 ChatRequestHeaders attribute，行为与现状一致
        stubStoreRow();
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.empty());

        service.resumeWithConfirmEvents(SID, null,
            List.of(Map.of("tool_call_id", "call-1", "confirmed", true)), null)
            .collectList().block();

        var captor = org.mockito.ArgumentCaptor.forClass(RuntimeContext.class);
        verify(agent).streamEvents(anyList(), captor.capture());
        assertNull(captor.getValue().get(io.agentmanager.framework.mcp.ChatRequestHeaders.class));
    }

    @Test
    void resumeWithConfirmEventsCarriesSnapshotSystemPromptInMetadata() {
        // per-turn systemPrompt 链路·恢复段：挂起快照的 systemPrompt 经 buildResumeMsg 写回
        // 恢复消息 metadata（TurnSystemPromptMiddleware 从末条 USER 消息提取）——不回填则
        // 恢复轮静默丢失本轮指令（挂起前 ChatStreamController 门控放行的原文不续用）
        var row = new ConfirmContextStore.StoredRow(
            List.of(toolUseBlock("call-1")), "reply-1", Instant.now(), null, null, null,
            "focus on approval flow");
        when(confirmContextStore.consume(anyString())).thenReturn(row);
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.empty());

        service.resumeWithConfirmEvents(SID, null,
            List.of(Map.of("tool_call_id", "call-1", "confirmed", true)), null)
            .collectList().block();

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent).streamEvents(captor.capture(), any(RuntimeContext.class));
        assertEquals("focus on approval flow",
            captor.getValue().get(0).getMetadata()
                .get(TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY),
            "恢复消息 metadata 必须携带挂起快照的 systemPrompt 原文");
    }

    // ---------- 6.3 resumeWithConfirm（同步） ----------

    @Test
    void resumeWithConfirmShouldPassConfirmResultsAndReturnFinalReply() {
        stubStoreRow();
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("done");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(msg));

        var result = service.resumeWithConfirm(SID, null, List.of(Map.<String, Object>of(
            "tool_call_id", "call-1", "confirmed", true, "accept_rule", false)));

        assertEquals("done", result.get("response"));
        assertEquals(SID, result.get("thread_id"));

        // 校验传给 agent 的消息携带 confirm_results metadata（含原始 ToolUseBlock）
        verify(agent).call(argThat((java.util.List<Msg> msgs) -> {
            if (msgs.isEmpty()) return false;
            var m = msgs.get(0);
            Object raw = m.getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
            if (!(raw instanceof List<?> list) || list.size() != 1) return false;
            var cr = (ConfirmResult) list.get(0);
            return cr.isConfirmed()
                && "call-1".equals(cr.getToolCall().getId())
                && "get_weather".equals(cr.getToolCall().getName());
        }), any(RuntimeContext.class));
    }

    @Test
    void resumeWithConfirmShouldSupportReject() {
        stubStoreRow();
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("rejected and continue");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(msg));

        service.resumeWithConfirm(SID, null, List.of(Map.<String, Object>of(
            "tool_call_id", "call-1", "confirmed", false, "accept_rule", false)));

        verify(agent).call(argThat((java.util.List<Msg> msgs) -> {
            var raw = msgs.get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
            if (!(raw instanceof List<?> list) || list.size() != 1) return false;
            var cr = (ConfirmResult) list.get(0);
            return !cr.isConfirmed() && "call-1".equals(cr.getToolCall().getId());
        }), any(RuntimeContext.class));
    }

    @Test
    void resumeWithConfirmShouldCarrySkillsWhitelistIntoResumeMessage() {
        // issue #264：恢复消息必须回填挂起轮 skills，否则 SkillFilterMiddleware 读不到
        // 最后一条 USER 消息的 metadata.skills，恢复轮静默回落全部技能
        stubStoreRow(List.of("refund-policy", "order-query"));
        var reply = mock(Msg.class);
        when(reply.getTextContent()).thenReturn("done");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(reply));

        service.resumeWithConfirm(SID, null, List.of(Map.<String, Object>of(
            "tool_call_id", "call-1", "confirmed", true)));

        verify(agent).call(argThat((List<Msg> msgs) ->
            List.of("refund-policy", "order-query").equals(
                msgs.get(0).getMetadata().get(SkillFilterMiddleware.METADATA_SKILLS_KEY))),
            any(RuntimeContext.class));
    }

    @Test
    void resumeWithConfirmShouldPreserveExplicitEmptySkills() {
        // [] = 挂起轮显式无技能：恢复轮必须继续无技能，不能退化为“未声明=全部”
        stubStoreRow(List.of());
        var reply = mock(Msg.class);
        when(reply.getTextContent()).thenReturn("done");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(reply));

        service.resumeWithConfirm(SID, null, List.of(Map.<String, Object>of(
            "tool_call_id", "call-1", "confirmed", true)));

        verify(agent).call(argThat((List<Msg> msgs) ->
            List.of().equals(msgs.get(0).getMetadata().get(SkillFilterMiddleware.METADATA_SKILLS_KEY))),
            any(RuntimeContext.class));
    }

    @Test
    void resumeWithConfirmShouldNotCarrySkillsWhenUnset() {
        // null = 挂起轮未声明：恢复消息不写 skills 键（存量行为逐字节不变）
        stubStoreRow();
        var reply = mock(Msg.class);
        when(reply.getTextContent()).thenReturn("done");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(reply));

        service.resumeWithConfirm(SID, null, List.of(Map.<String, Object>of(
            "tool_call_id", "call-1", "confirmed", true)));

        verify(agent).call(argThat((List<Msg> msgs) ->
            !msgs.get(0).getMetadata().containsKey(SkillFilterMiddleware.METADATA_SKILLS_KEY)),
            any(RuntimeContext.class));
    }

    @Test
    void resumeWithConfirmShouldApproveOnlyExplicitBooleanTrue() {
        stubStoreRow();
        var reply = mock(Msg.class);
        when(reply.getTextContent()).thenReturn("done");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(reply));
        var decisions = new Object[] { null, "true", "false", 1, false, true };
        for (var decision : decisions) {
            var result = new java.util.HashMap<String, Object>();
            result.put("tool_call_id", "call-1");
            if (decision != null) result.put("confirmed", decision);
            service.resumeWithConfirm(SID, null, List.of(result));
        }
        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent, times(decisions.length)).call(captor.capture(), any(RuntimeContext.class));
        for (int i = 0; i < decisions.length; i++) {
            var raw = (List<?>) captor.getAllValues().get(i).get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
            var result = (ConfirmResult) raw.get(0);
            assertEquals(Boolean.TRUE.equals(decisions[i]), result.isConfirmed(), "confirmed=" + decisions[i]);
        }
    }

    @Test
    void resumeWithConfirmShould404WhenNoStoredRow() {
        when(confirmContextStore.consume(anyString()))
            .thenThrow(new AgentRuntimeService.ConfirmContextNotFoundException(SID));
        when(agent.call(anyList(), any(RuntimeContext.class)))
            .thenReturn(Mono.just(mock(Msg.class)));
        assertThrows(AgentRuntimeService.ConfirmContextNotFoundException.class,
            () -> service.resumeWithConfirm(SID, null,
                List.of(Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true))));
    }

    @Test
    void resumeWithConfirmShould409OnDuplicateConfirm() {
        stubStoreRow();
        when(confirmContextStore.consume(anyString()))
            .thenReturn(new ConfirmContextStore.StoredRow(
                List.of(toolUseBlock("call-1")), "reply-1", Instant.now(), null, null))
            .thenThrow(new AgentRuntimeService.ConfirmAlreadyConsumedException(SID));
        var msg = mock(Msg.class);
        when(msg.getTextContent()).thenReturn("ok");
        when(agent.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(msg));
        var body = List.of(Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true));

        service.resumeWithConfirm(SID, null, body);
        assertThrows(AgentRuntimeService.ConfirmAlreadyConsumedException.class,
            () -> service.resumeWithConfirm(SID, null, body));
    }

    @Test
    void resumeWithConfirmShouldRejectUnknownToolCallId() {
        stubStoreRow();
        assertThrows(IllegalArgumentException.class,
            () -> service.resumeWithConfirm(SID, null,
                List.of(Map.<String, Object>of("tool_call_id", "call-nope", "confirmed", true))));
    }

    // ---------- 6.3 resumeWithConfirmStream（流式，无总线扇出） ----------

    @Test
    void resumeWithConfirmStreamShouldEmitDoneAndCompleted() {
        stubStoreRow();
        var end = new io.agentscope.core.event.AgentEndEvent("reply-2");
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.just(end));

        var frames = service.resumeWithConfirmStream(SID, null,
            List.of(Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true))).collectList().block();

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> "done".equals(f.get("type"))));
        assertTrue(frames.stream().anyMatch(f -> "completed".equals(f.get("state"))));
    }

    @Test
    void resumeWithConfirmStreamShouldEmitErrorFrameWhenNoStoredRow() {
        when(confirmContextStore.consume(anyString()))
            .thenThrow(new AgentRuntimeService.ConfirmContextNotFoundException(SID));
        var frames = service.resumeWithConfirmStream(SID, null,
            List.of(Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true))).collectList().block();

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f ->
            "error".equals(f.get("type"))
                && String.valueOf(f.get("error")).contains("confirm_context_not_found")));
        assertTrue(frames.stream().anyMatch(f -> "done".equals(f.get("type"))));
    }

    // ---------- D1 修复回归：表内完整参数优先于 state 重建 ----------

    /**
     * 回归（D1）：SDK 落 agent_state 的 asking tool_use.input 恒为空 {}，
     * 若恢复时优先用 state 重建，工具会收到空参数而失败。
     * 本用例让 agentStateReader 返回一个"参数为空"的 state 快照 + 表内提供完整参数，
     * 断言恢复消息 metadata 里的 ConfirmResult 携带的是**表内完整参数**。
     */
    @Test
    void resumeConfirmShouldPreferTableParamsOverEmptyStateInput() {
        var fullParams = new LinkedHashMap<String, Object>();
        fullParams.put("application_id", "APP-0001");
        var tableBlock = new ToolUseBlock("call-1", "submit_application", fullParams, null, null,
            io.agentscope.core.message.ToolCallState.ASKING);
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(tableBlock), Instant.now(), null, null)));

        // state 侧：同名工具但参数为空（实测 SDK 行为）
        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        var emptyBlock = new ToolUseBlock("call-1", "submit_application",
            Map.of(), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        // asking 列表非空是快照"命中"的判据（isEmpty 只看该列表）
        var askingEntry = new LinkedHashMap<String, Object>();
        askingEntry.put("tool_call_id", "call-1");
        askingEntry.put("name", "submit_application");
        askingEntry.put("input", Map.of());
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(askingEntry), Map.of("call-1", emptyBlock), "reply-1",
                Map.of("session_id", "gw-1", "user_id", "alice")));

        // 复用同一 OafConfig 形状的实例（tenantPrefix 用 acme/test-agent → acme-test-agent__）
        var oaf = new OafConfig(
            "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
            "Test agent", "@acme", "MIT",
            List.of("test"), "you are a helper.",
            List.of(), List.of(), List.of(), List.of(), List.of(),
            new OafConfig.ModelConfig("openai", "gpt-4", ""),
            new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
            new OafConfig.MemoryConfig("editable", Map.of()),
            Map.of()
        );
        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(oaf, agent2, List.of(), confirmContextStore);
        svc.setAgentStateReader(stateReader);

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent2).call(captor.capture(), any(RuntimeContext.class));
        var raw = (List<?>) captor.getValue().get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
        var confirmResult = (ConfirmResult) raw.get(0);
        assertEquals(Map.of("application_id", "APP-0001"), confirmResult.getToolCall().getInput(),
            "恢复执行必须携带表内完整参数，而非 state 的空 input");
    }

    /** state 无挂起 + 表无行 → 404（语义不回归） */
    @Test
    void resumeConfirmShouldStill404WhenBothSourcesEmpty() {
        when(confirmContextStore.findPending(anyString())).thenReturn(java.util.Optional.empty());
        when(confirmContextStore.consume(anyString()))
            .thenThrow(new AgentRuntimeService.ConfirmContextNotFoundException(SID));
        assertThrows(AgentRuntimeService.ConfirmContextNotFoundException.class,
            () -> service.resumeWithConfirm(SID, null,
                List.of(Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true))));
    }

    // ========== content=null 回归修复（fix: Schema validation error: argument "content" is null） ==========

    private static final OafConfig OAF = new OafConfig(
        "test-agent", "acme", "test-agent", "1.0.0", "acme/test-agent",
        "Test agent", "@acme", "MIT",
        List.of("test"), "you are a helper.",
        List.of(), List.of(), List.of(), List.of(), List.of(),
        new OafConfig.ModelConfig("openai", "gpt-4", ""),
        new OafConfig.RuntimeConfig(0.7, 4096, false, "default"),
        new OafConfig.MemoryConfig("editable", Map.of()),
        Map.of()
    );

    /**
     * state 路径回归（线上故障场景：confirm_context 行被 TTL 清理，恢复回落 agent_state）：
     * 快照重建的 ToolUseBlock 必须 content 非空（ToolValidator 用 content 做 schema 校验，
     * null 即抛 'argument "content" is null'）且 input 完好（工具实参来源）。
     * 构造真实 AgentStateReader + 线上实测形态的 state_data（asking 块 input={}、content="{}"），
     * 通过 ConfirmResult 携带的块断言两路参数。
     */
    @Test
    void stateFallbackShouldRebuildBlocksWithNonNullContentAndCompleteInput() throws Exception {
        // 线上 DB 实测形态：SDK 挂起落 state 的 asking 块 input 为空对象、content 为 "{}"
        //（参数只存在于 confirm_context / permission_ask，TTL 清理后仅剩 state）
        var stateData = """
            {"session_id":"gw-3f20f08c5499","user_id":"webui-u1","context":[
               {"role":"USER","content":[{"type":"text","text":"发布服务"}]},
               {"role":"ASSISTANT",
                "content":[{"type":"tool_use","id":"call-1","name":"publish_service",
                  "input":{},"content":"{}","state":"asking"}],
                "metadata":{"agentscope_confirm_request_reply_id":"reply-1"}}
             ]}
            """;
        var dataSource = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        var reader = new AgentStateReader(dataSource) {
            @Override
            public String loadStateData(String sessionId) {
                return stateData;   // 免去真实 DB：注入实测形态的 state JSON
            }
        };

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);
        svc.setAgentStateReader(reader);

        // 表无行（TTL 清理）→ 走 state fallback
        when(confirmContextStore.findPending(anyString())).thenReturn(java.util.Optional.empty());

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent2).call(captor.capture(), any(RuntimeContext.class));
        var raw = (List<?>) captor.getValue().get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
        var confirmResult = (ConfirmResult) raw.get(0);
        var block = confirmResult.getToolCall();

        // 修复点①：到达 SDK ToolValidator 的 content 必须非 null（原本恒 null → 校验崩溃）
        assertNotNull(block.getContent(), "重建块 content 必须非空，否则 ToolValidator 抛 content is null");
        assertEquals("{}", block.getContent(), "state 块携带原始 content 时原样回填");
        // 修复点②：input 是普通 Map（JsonNode 形态会被 instanceof 判断丢成空 Map）
        assertNotNull(block.getInput());
        assertEquals(java.util.Map.of(), block.getInput(), "input 保持 SDK 落盘形态（空对象）");
    }

    /**
     * state 路径回归（老数据形态：asking 块无 content 字段）：
     * 重建块 content 必须回填为 input 的 JSON 字符串（恒不落 null）。
     */
    @Test
    void stateFallbackShouldBackfillContentFromInputWhenBlockHasNoContent() throws Exception {
        var stateData = """
            {"session_id":"gw-3f20f08c5499","user_id":"webui-u1","context":[
               {"role":"ASSISTANT",
                "content":[{"type":"tool_use","id":"call-1","name":"publish_service",
                  "input":{"packageId":166},"state":"asking"}],
                "metadata":{"agentscope_confirm_request_reply_id":"reply-1"}}
             ]}
            """;
        var dataSource = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        var reader = new AgentStateReader(dataSource) {
            @Override
            public String loadStateData(String sessionId) {
                return stateData;
            }
        };

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);
        svc.setAgentStateReader(reader);
        when(confirmContextStore.findPending(anyString())).thenReturn(java.util.Optional.empty());

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent2).call(captor.capture(), any(RuntimeContext.class));
        var raw = (List<?>) captor.getValue().get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
        var block = ((ConfirmResult) raw.get(0)).getToolCall();

        assertEquals("{\"packageId\":166}", block.getContent(),
            "块无 content 时必须回填 input 的 JSON 字符串（ToolValidator 校验不落 null）");
        assertEquals(Map.of("packageId", 166), block.getInput(), "input 完好传递（工具实参来源）");
    }

    /**
     * table 路径回归：ConfirmContextStore.toToolCalls 已做 content 回填（9f3fff5），
     * 表行恢复的 ConfirmResult 块 content 必须非空、input 完好——防回归守门。
     */
    @Test
    void tablePathShouldCarryNonNullContentAndCompleteInput() {
        var tableBlock = new ToolUseBlock("call-1", "publish_service",
            Map.of("packageId", 166), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(tableBlock), Instant.now(), null, null)));

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);
        // state 侧无挂起（空快照），走表路径
        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(), java.util.Map.of(), "",
                java.util.Map.of("session_id", "", "user_id", "")));
        svc.setAgentStateReader(stateReader);

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent2).call(captor.capture(), any(RuntimeContext.class));
        var raw = (List<?>) captor.getValue().get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
        var confirmResult = (ConfirmResult) raw.get(0);
        assertEquals(Map.of("packageId", 166), confirmResult.getToolCall().getInput(),
            "表路径携带完整参数（D1 语义不回归）");
    }

    /**
     * 回归（e2e R5 根因）：confirm 抢到锁时 ASKING 快照可能还没落库（state 侧为 null），
     * 此时恢复身份**只能**来自 confirm_context 表行。若 resolveConfirmContext 改成先读 state，
     * runtimeSessionId/runtimeUserId 双双落空 → buildResumeContext 回落 fullThreadId 兜底槽
     * → 用一个从未存在过的会话 key 恢复，整个上下文丢失（工具空参数、回复对不上话）。
     */
    @Test
    void resumeConfirmShouldTakeRuntimeIdentityFromTableRowWhenStateSnapshotMissing() {
        var tableBlock = new ToolUseBlock("call-1", "publish_service",
            Map.of("packageId", 166), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        // 表行带 Channel 网关真实身份（sessionId=gw-hash、userId=peer）；PER_PEER 形态
        // 的 gw-hash 按会话独立（此处用非遗留值验证透传，遗留共享值翻译见下方专测）
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(tableBlock), Instant.now(), "gw-peerunique01", "peer-user")));

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);
        // state 侧读不到挂起：confirm 抢锁早于 ask 段 AGENT_END 收尾落库，正是 R5 实测时序
        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(), java.util.Map.of(), "", java.util.Map.of("session_id", "", "user_id", "")));
        svc.setAgentStateReader(stateReader);

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        verify(agent2).call(anyList(), argThat((RuntimeContext ctx) ->
            "gw-peerunique01".equals(ctx.getSessionId()) && "peer-user".equals(ctx.getUserId())));
    }

    /**
     * issue #87 PER_PEER 切换的升级窗口兼容：存量 confirm_context 行的
     * runtime_session_id 仍是 MAIN 形态全进程共享 gw-hash（gw-3f20f08c5499），
     * 恢复时必须按 runtime_user_id（=peer）重推导 PER_PEER 会话 id——原样使用会
     * 恢复到不存在的共享会话（SDK 侧槽位已被 V9 迁移重键），丢全部上下文。
     */
    @Test
    void resumeConfirmShouldTranslateLegacySharedGwSessionIdToPerPeer() {
        var tableBlock = new ToolUseBlock("call-1", "publish_service",
            Map.of("packageId", 166), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        // 升级瞬间挂起中的旧行：MAIN 共享 gw-hash
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(tableBlock), Instant.now(), "gw-3f20f08c5499", "peer-user")));

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        // 期望 = channelGatewaySessionId(peer) 的 PER_PEER 派生值（与 V9 迁移后的
        // agent_state 槽位一致），且不再是共享值
        var expected = svc.channelGatewaySessionId("peer-user");
        assertNotEquals("gw-3f20f08c5499", expected);
        verify(agent2).call(anyList(), argThat((RuntimeContext ctx) ->
            expected.equals(ctx.getSessionId()) && "peer-user".equals(ctx.getUserId())));
    }

    /**
     * 网关会话 id 派生钉子（issue #87）：PER_PEER canonicalKey = "chatui|r:{peer}|x:agentId=main"。
     * 期望值经真实 MySQL SHA2 与 Python hashlib 三方交叉验证（V9 迁移同式）；
     * SDK 升级若改变派生（DmScope/extra 排序/哈希截断），此测试率先红。
     */
    @Test
    void channelGatewaySessionIdShouldMatchSdkPerPeerCanonicalKey() {
        assertEquals("gw-a580c3c8af63", service.channelGatewaySessionId("webui-abc-123"));
        assertNotEquals(service.channelGatewaySessionId("u-1"), service.channelGatewaySessionId("u-2"),
            "每会话独立 gw-hash（并发闸门按会话互斥的前提）");
    }

    /**
     * 身份优先级（resolveConfirmContext 表行分支）：表行身份与 state 身份**同时**非空时
     * 必须取表行——storeConfirmContext 在 permission_ask 广播前同步落库，是权威身份；
     * state 快照随 ask 段收尾才落库，可能滞后。取错侧 → 网关会话 key 漂移。
     */
    @Test
    void resumeConfirmShouldPreferTableRuntimeIdentityOverStateIdentity() {
        var tableBlock = new ToolUseBlock("call-1", "publish_service",
            Map.of("packageId", 166), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(tableBlock), Instant.now(), "gw-tableauth", "peer-from-table")));

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);
        // state 侧快照命中且身份非空（gw-state/alice）——仍不得覆盖表行身份
        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        var stateBlock = new ToolUseBlock("call-1", "publish_service",
            Map.of("packageId", 166), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        var askingEntry = new LinkedHashMap<String, Object>();
        askingEntry.put("tool_call_id", "call-1");
        askingEntry.put("name", "publish_service");
        askingEntry.put("input", Map.of("packageId", 166));
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(askingEntry), Map.of("call-1", stateBlock), "reply-1",
                Map.of("session_id", "gw-state", "user_id", "alice")));
        svc.setAgentStateReader(stateReader);

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        verify(agent2).call(anyList(), argThat((RuntimeContext ctx) ->
            "gw-tableauth".equals(ctx.getSessionId()) && "peer-from-table".equals(ctx.getUserId())));
    }

    /**
     * 表块 input 为空（反向异常）且 state 同 id 参数完好：enrich 后 content 同步取 state 侧
     * 完整参数 JSON——若保留表侧 "{}" 会误报缺参（参数校验失败），修复见 enrichWithStateInput。
     */
    @Test
    void enrichFromStateShouldSyncContentWithStateParams() {
        var tableBlock = new ToolUseBlock("call-1", "publish_service",
            Map.of(), "{}", null, io.agentscope.core.message.ToolCallState.ASKING);
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(tableBlock), Instant.now(), null, null)));

        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        var stateBlock = new ToolUseBlock("call-1", "publish_service",
            new LinkedHashMap<>(Map.of("packageId", 166)), "{\"packageId\":166}", null,
            io.agentscope.core.message.ToolCallState.ASKING);
        var askingEntry = new LinkedHashMap<String, Object>();
        askingEntry.put("tool_call_id", "call-1");
        askingEntry.put("name", "publish_service");
        askingEntry.put("input", new LinkedHashMap<>(Map.of("packageId", 166)));
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(askingEntry), Map.of("call-1", stateBlock), "reply-1",
                Map.of("session_id", "gw-1", "user_id", "alice")));

        var agent2 = mock(HarnessAgent.class);
        var replyMsg = mock(Msg.class);
        when(replyMsg.getTextContent()).thenReturn("ok");
        when(agent2.call(anyList(), any(RuntimeContext.class))).thenReturn(Mono.just(replyMsg));
        var svc = new AgentRuntimeService(OAF, agent2, List.of(), confirmContextStore);
        svc.setAgentStateReader(stateReader);

        svc.resumeWithConfirm(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)));

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent2).call(captor.capture(), any(RuntimeContext.class));
        var raw = (List<?>) captor.getValue().get(0).getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
        var block = ((ConfirmResult) raw.get(0)).getToolCall();
        assertEquals(Map.of("packageId", 166), block.getInput(), "input 取 state 侧完好参数");
        assertEquals("{\"packageId\":166}", block.getContent(), "content 与 state 侧参数保持一致");
    }

    // ---------- ASKING 预检（issue #47/#48）：chat 入口拒绝的双源判定 ----------

    /** state 有 ASKING 快照（表无行）→ true：SDK 权威源优先命中 */
    @Test
    void hasPendingConfirmShouldHitOnStateSnapshot() {
        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        var askingEntry = Map.<String, Object>of("tool_call_id", "call-1");
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(askingEntry), Map.of(), "reply-1",
                Map.of("session_id", "", "user_id", "")));
        when(confirmContextStore.findPending(anyString())).thenReturn(java.util.Optional.empty());
        service.setAgentStateReader(stateReader);

        assertTrue(service.hasPendingConfirm(SID));
    }

    /** state 空（未写入/读失败）但 confirm_context 仍有行 → true：兜底源生效 */
    @Test
    void hasPendingConfirmShouldFallBackToConfirmContextRow() {
        var stateReader = mock(io.agentmanager.framework.service.AgentStateReader.class);
        when(stateReader.loadAskingSnapshot(any(), any())).thenReturn(
            new io.agentmanager.framework.service.AgentStateReader.AskingSnapshot(
                List.of(), Map.of(), "", Map.of("session_id", "", "user_id", "")));
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(toolUseBlock("call-1")), Instant.now(), null, null)));
        service.setAgentStateReader(stateReader);

        assertTrue(service.hasPendingConfirm(SID));
    }

    /** 两源皆空 → false（setUp 的 service 未装配 stateReader，null 分支一并覆盖） */
    @Test
    void hasPendingConfirmShouldBeFalseWhenBothSourcesEmpty() {
        when(confirmContextStore.findPending(anyString())).thenReturn(java.util.Optional.empty());

        assertFalse(service.hasPendingConfirm(SID));
    }

    // ---------- findPendingConfirm（status 端点/观察者 probe）：FIFO 头 + 远程行透出 ----------

    /** 远程行 → additive 透出 confirm_key/remote_task（Debug Console 刷新恢复依赖） */
    @Test
    void findPendingConfirmShouldExposeRemoteRowFields() {
        var remoteTask = Map.<String, Object>of("service", "order-agent", "task_id", "task-9");
        when(confirmContextStore.findHeadPending("acme-test-agent__t1")).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "acme-test-agent__t1", "task:task-9", "reply-9",
                List.of(toolUseBlock("call-9")), Instant.now(), null, null, remoteTask)));

        var payload = service.findPendingConfirm(SID);

        assertNotNull(payload);
        assertEquals("task:task-9", payload.get("confirm_key"));
        assertEquals(remoteTask, payload.get("remote_task"));
        assertEquals("reply-9", payload.get("reply_id"));
    }

    /** 远程行 reply_id=NULL（Bridge 落卡真实形态）→ 不 NPE，回落空串（CR P0-1 回归） */
    @Test
    void findPendingConfirmShouldTolerateNullReplyIdOnRemoteRow() {
        var remoteTask = Map.<String, Object>of("service", "order-agent", "task_id", "task-9");
        when(confirmContextStore.findHeadPending("acme-test-agent__t1")).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "acme-test-agent__t1", "task:task-9", null,
                List.of(toolUseBlock("call-9")), Instant.now(), null, null, remoteTask)));

        var payload = service.findPendingConfirm(SID);

        assertNotNull(payload);
        assertEquals("", payload.get("reply_id"));
        assertEquals("task:task-9", payload.get("confirm_key"));
    }

    /** 本地行 → 不带 confirm_key/remote_task（前端既有字段零改动） */
    @Test
    void findPendingConfirmShouldNotExposeRemoteFieldsForLocalRow() {
        when(confirmContextStore.findHeadPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "reply-1", List.of(toolUseBlock("call-1")), Instant.now(), null, null)));

        var payload = service.findPendingConfirm(SID);

        assertNotNull(payload);
        assertFalse(payload.containsKey("confirm_key"));
        assertFalse(payload.containsKey("remote_task"));
    }

    /** 无待确认行 → null（status 据此给 idle/completed 而非 waiting_confirm） */
    @Test
    void findPendingConfirmShouldReturnNullWhenNoPendingRow() {
        when(confirmContextStore.findHeadPending(anyString())).thenReturn(java.util.Optional.empty());

        assertNull(service.findPendingConfirm(SID));
    }

    // ---------- 幽灵卡抑制（F20）：PROPAGATE 转发的远程 ask 不落 local 行 ----------

    /** ask 的 tool_call_id 命中未消费远程行锚点 → 跳过落库（远程行是唯一有效决策路由） */
    @Test
    void putConfirmContextShouldSuppressPropagatedRemoteAsk() {
        var ghostRow = new ConfirmContextStore.PendingConfirm(
            "acme-test-agent__t1", "task:t-9", "child-reply",
            List.of(), Instant.now(), null, null,
            Map.of("service", "booking", "task_id", "t-9",
                "tool_calls", List.of(Map.of("id", "call-1", "name", "create_order"))));
        when(confirmContextStore.findUnconsumedRemote("acme-test-agent__t1"))
            .thenReturn(List.of(ghostRow));

        service.putConfirmContext("acme-test-agent__t1",
            askEvent("reply-1", toolUseBlock("call-1")), null, null);

        verify(confirmContextStore, never()).put(anyString(), anyList(), any(), any(), any(), any());
    }

    /** Channel 链路形态：远程行以 raw sid 存储（比 fullThreadId 短），双形态查询命中抑制 */
    @Test
    void putConfirmContextShouldSuppressWhenRemoteRowStoredUnderRawSid() {
        var ghostRow = new ConfirmContextStore.PendingConfirm(
            "t1", "task:t-9", "child-reply",
            List.of(), Instant.now(), null, null,
            Map.of("service", "booking", "task_id", "t-9",
                "tool_calls", List.of(Map.of("id", "call-1", "name", "create_order"))));
        // 长/短两形态查询都 stub 命中即证明双形态展开生效（raw sid 行仅被短键查询命中）
        when(confirmContextStore.findUnconsumedRemote("acme-test-agent__t1"))
            .thenReturn(List.of());
        when(confirmContextStore.findUnconsumedRemote("t1")).thenReturn(List.of(ghostRow));

        service.putConfirmContext("acme-test-agent__t1",
            askEvent("reply-1", toolUseBlock("call-1")), null, null);

        verify(confirmContextStore, never()).put(anyString(), anyList(), any(), any(), any(), any());
        verify(confirmContextStore).findUnconsumedRemote("t1");
    }

    /** 本地自有 ask（id 不在远程锚点）→ 照常落库，HITL 行为不变 */
    @Test
    void putConfirmContextShouldStoreGenuineLocalAsk() {
        when(confirmContextStore.findUnconsumedRemote(anyString())).thenReturn(List.of());

        service.putConfirmContext("acme-test-agent__t1",
            askEvent("reply-1", toolUseBlock("call-1")), null, null);

        verify(confirmContextStore).put(eq("acme-test-agent__t1"), anyList(), any(), any(), any(), any());
    }

    /** 恢复段再次挂起时读取原轮名单（issue #264）：优先未消费行，其次最近已消费行 */
    @Test
    void pendingTurnSkillsShouldPreferUnconsumedThenFallbackConsumed() {
        var row = new ConfirmContextStore.PendingConfirm(
            "acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY, "reply-1",
            List.of(toolUseBlock("call-1")), Instant.now(), null, null, null,
            List.of("refund-policy"));
        when(confirmContextStore.findPending("acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY))
            .thenReturn(java.util.Optional.of(row));
        assertEquals(List.of("refund-policy"), service.pendingTurnSkills(SID));

        when(confirmContextStore.findPending("acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY))
            .thenReturn(java.util.Optional.empty());
        when(confirmContextStore.findLastConsumedLocal("acme-test-agent__t1"))
            .thenReturn(java.util.Optional.of(row));
        assertEquals(List.of("refund-policy"), service.pendingTurnSkills(SID));
    }

    /** 远程行锚点损坏/无 tool_calls → fail-open 照常落库（不因去重逻辑阻断真实本地 ask） */
    @Test
    void putConfirmContextShouldFailOpenWhenAnchorDamaged() {
        var brokenRow = new ConfirmContextStore.PendingConfirm(
            "acme-test-agent__t1", "task:t-9", "child-reply",
            List.of(), Instant.now(), null, null,
            Map.of("service", "booking", "task_id", "t-9"));
        when(confirmContextStore.findUnconsumedRemote(anyString())).thenReturn(List.of(brokenRow));

        service.putConfirmContext("acme-test-agent__t1",
            askEvent("reply-1", toolUseBlock("call-1")), null, null);

        verify(confirmContextStore).put(eq("acme-test-agent__t1"), anyList(), any(), any(), any(), any());
    }
    @Test
    void storeConfirmContextShouldPersistConnectorsSnapshot() {
        when(confirmContextStore.findUnconsumedRemote(anyString())).thenReturn(List.of());
        var connectors = List.of(
            new io.agentmanager.framework.connector.ConnectorSpec("jira", "1.2.0"));
        service.storeConfirmContext(SID, askEvent("reply-1", toolUseBlock("call-1")),
            List.of("ops"), "prompt", "{}", connectors);
        verify(confirmContextStore).put(eq("acme-test-agent__t1"), anyList(), eq("reply-1"),
            any(), any(), eq(List.of("ops")), eq("prompt"), eq("{}"), eq(connectors));
    }

    @Test
    void pendingTurnConnectorsShouldPreferUnconsumedThenFallbackConsumed() {
        var connectors = List.of(new io.agentmanager.framework.connector.ConnectorSpec("jira", "1.2.0"));
        var row = new ConfirmContextStore.PendingConfirm(
            "acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY, "reply-1",
            List.of(toolUseBlock("call-1")), Instant.now(), null, null, null,
            List.of("ops"), null, null, connectors);
        when(confirmContextStore.findPending("acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY))
            .thenReturn(java.util.Optional.of(row));
        assertEquals(connectors, service.pendingTurnConnectors(SID));

        when(confirmContextStore.findPending("acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY))
            .thenReturn(java.util.Optional.empty());
        when(confirmContextStore.findLastConsumedLocal("acme-test-agent__t1"))
            .thenReturn(java.util.Optional.of(row));
        assertEquals(connectors, service.pendingTurnConnectors(SID));
    }

    @Test
    void resumeConfirmShouldRestoreConnectorsSnapshotIntoResumeMessage() {
        var connectors = List.of(new io.agentmanager.framework.connector.ConnectorSpec("jira", "1.2.0"));
        var tableBlock = new ToolUseBlock("call-1", "mcp__jira__v1-2-0__search",
            Map.of("q", "x"), null, null, io.agentscope.core.message.ToolCallState.ASKING);
        when(confirmContextStore.findPending(anyString())).thenReturn(
            java.util.Optional.of(new ConfirmContextStore.PendingConfirm(
                "acme-test-agent__t1", ConfirmContextStore.LOCAL_KEY, "reply-1",
                List.of(tableBlock), Instant.now(), null, null, null,
                List.of("ops"), "prompt", null, connectors)));
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.empty());
        var svc = new AgentRuntimeService(OAF, agent, List.of(), confirmContextStore);

        svc.resumeWithConfirmEvents(SID, null, List.of(
            Map.<String, Object>of("tool_call_id", "call-1", "confirmed", true)), null)
            .collectList().block();

        @SuppressWarnings("unchecked")
        var captor = org.mockito.ArgumentCaptor.forClass((Class<List<Msg>>) (Class<?>) List.class);
        verify(agent).streamEvents(captor.capture(), any(RuntimeContext.class));
        var metadata = captor.getValue().get(0).getMetadata();
        assertEquals(connectors, metadata.get(ConnectorToolFilterMiddleware.METADATA_CONNECTORS_KEY));
        assertEquals(List.of("ops"), metadata.get(SkillFilterMiddleware.METADATA_SKILLS_KEY));
        assertEquals("prompt", metadata.get(TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY));
    }


    // ---------- V30 structured_output 恢复消费（confirm_context.output_schema） ----------

    /**
     * 挂起轮带 output_schema：同步恢复必须走 streamStructured（本测试未装配 sessionModelResolver
     * → activeModel==null → StructuredEventBridge 直接委托 HarnessAgent 四参 stream 重载），
     * 并把 AGENT_RESULT 消息上的 _structured_output metadata 透出为 structured_output 字段；
     * 不得再走普通 call。
     */
    @Test
    void resumeWithConfirmShouldReturnStructuredOutputWhenSchemaPersisted() {
        var row = new ConfirmContextStore.StoredRow(
            List.of(toolUseBlock("call-1")), "reply-1", Instant.now(), null, null, null, null,
            "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}");
        when(confirmContextStore.consume(anyString())).thenReturn(row);
        var resultMsg = Msg.builder()
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .metadata(Map.of("_structured_output", Map.of("city", "上海")))
            .build();
        when(agent.stream(anyList(), any(io.agentscope.core.agent.StreamOptions.class),
            any(com.fasterxml.jackson.databind.JsonNode.class), any(RuntimeContext.class)))
            .thenReturn(Flux.just(new io.agentscope.core.agent.Event(
                io.agentscope.core.agent.EventType.AGENT_RESULT, resultMsg, true)));

        var result = service.resumeWithConfirm(SID, null,
            List.of(Map.of("tool_call_id", "call-1", "confirmed", true)));

        assertEquals(Map.of("city", "上海"), result.get("structured_output"),
            "恢复结果必须透出挂起轮 schema 约束下的结构化数据");
        verify(agent).stream(anyList(), any(io.agentscope.core.agent.StreamOptions.class),
            any(com.fasterxml.jackson.databind.JsonNode.class), any(RuntimeContext.class));
        verify(agent, never()).call(anyList(), any(RuntimeContext.class));
    }

    /**
     * 持久化的 output_schema 是坏 JSON：恢复段必须吞掉解析失败（仅 warn）回落普通事件流，
     * 既不报错中断、也不触发结构化 stream——恢复链路不能因 schema 损坏而不可用。
     */
    @Test
    void resumeWithConfirmEventsShouldFallBackToPlainStreamWhenPersistedSchemaInvalid() {
        var row = new ConfirmContextStore.StoredRow(
            List.of(toolUseBlock("call-1")), "reply-1", Instant.now(), null, null, null, null, "{bad");
        when(confirmContextStore.consume(anyString())).thenReturn(row);
        when(agent.streamEvents(anyList(), any(RuntimeContext.class))).thenReturn(Flux.empty());

        var events = service.resumeWithConfirmEvents(SID, null,
            List.of(Map.of("tool_call_id", "call-1", "confirmed", true)))
            .collectList().block();

        assertNotNull(events);
        assertTrue(events.isEmpty());
        verify(agent).streamEvents(anyList(), any(RuntimeContext.class));
        verify(agent, never()).stream(anyList(), any(io.agentscope.core.agent.StreamOptions.class),
            any(com.fasterxml.jackson.databind.JsonNode.class), any(RuntimeContext.class));
    }
}
