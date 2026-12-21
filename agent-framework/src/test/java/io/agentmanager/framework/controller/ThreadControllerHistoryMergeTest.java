package io.agentmanager.framework.controller;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.agentmanager.framework.service.AgentStateReader;
import io.agentmanager.framework.service.ConfirmContextStore;
import io.agentmanager.framework.service.ModelCatalog;
import io.agentmanager.framework.service.SessionEventStore;
import io.agentmanager.framework.service.SessionMessageStore;
import io.agentmanager.framework.service.SessionUserStore;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * history 归档双源合并单测（docs/session-history-archive-design.md §7）：
 * 合并顺序、压缩分隔条、origin 标注、分页游标、includeArchived=false 与存量会话回退、
 * 归档故障 fail-soft、reply_id 归档盖戳优先。
 */
class ThreadControllerHistoryMergeTest {

    private static final Timestamp TS = Timestamp.valueOf("2026-09-27 10:00:00");

    private DataSourceHolder ds;
    private ConfirmContextStore confirmContextStore;
    private SessionEventStore sessionEventStore;
    private AgentStateReader agentStateReader;
    private SessionMessageStore sessionMessageStore;
    private ThreadController controller;

    /** 简化 DB mock 载体（generatedFiles 等读库路径统一抛错走 catch） */
    private record DataSourceHolder(javax.sql.DataSource dataSource) {}

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = mock(javax.sql.DataSource.class);
        when(dataSource.getConnection()).thenThrow(new RuntimeException("skip db paths"));
        ds = new DataSourceHolder(dataSource);
        confirmContextStore = mock(ConfirmContextStore.class);
        when(confirmContextStore.findHeadPending(anyString())).thenReturn(java.util.Optional.empty());
        sessionEventStore = mock(SessionEventStore.class);
        agentStateReader = mock(AgentStateReader.class);
        sessionMessageStore = mock(SessionMessageStore.class);

        var sessionUserStore = mock(SessionUserStore.class);
        // 无映射行（null）= 存量会话，归属校验放行
        when(sessionUserStore.findUserIdBySession(anyString())).thenReturn(null);
        controller = new ThreadController(dataSource, confirmContextStore,
            sessionUserStore, sessionEventStore, agentStateReader,
            mock(ModelCatalog.class), 8000, true, sessionMessageStore);
    }

    private static SessionMessageStore.ArchivedRow row(long id, String msgId, String kind,
                                                       String role, String replyId, String msgJson) {
        return new SessionMessageStore.ArchivedRow(id, msgId, kind, role, replyId, null, msgJson, TS);
    }

    private static SessionMessageStore.ArchivedRow rowWithTrace(long id, String msgId, String kind,
                                                                String role, String replyId,
                                                                String traceId, String msgJson) {
        return new SessionMessageStore.ArchivedRow(id, msgId, kind, role, replyId, traceId, msgJson, TS);
    }

    private static final String MSG_M1 =
        "{\"id\":\"m1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}";
    private static final String MSG_M2_SUMMARY =
        "{\"id\":\"m2\",\"name\":\"__compaction_summary__\",\"role\":\"USER\","
            + "\"content\":[{\"type\":\"text\",\"text\":\"summary text\"}]}";
    private static final String MSG_M3 =
        "{\"id\":\"m3\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}";
    /** state：m3 已归档（应被跳过）+ m4 未归档尾部（应合入基底末尾） */
    private static final String STATE_DATA = "{\"session_id\":\"s1\",\"context\":["
        + "{\"id\":\"m3\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]},"
        + "{\"id\":\"m4\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"tail\"}]}]}";

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> messagesOf(org.springframework.http.ResponseEntity<Map<String, Object>> result) {
        return (List<Map<String, Object>>) result.getBody().get("messages");
    }

    // ===== 合并视图 =====

    @Test
    void mergedViewShouldRenderArchiveTimelineWithCompactionDivider() {
        when(agentStateReader.loadStateData("s1")).thenReturn(STATE_DATA);
        // 全会话归档集：m1/m2/m3 已归档（state 节点被跳过），m4 未归档（合入基底末尾）
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of("m1", "m2", "m3"));
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of(
            row(1, "m1", "message", "USER", null, MSG_M1),
            row(2, "m2", "compaction_summary", "USER", null, MSG_M2_SUMMARY),
            row(3, "m3", "message", "ASSISTANT", null, MSG_M3)));
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r-turn-1"));

        var result = controller.threadHistory("s1", null, true, 200, null);

        var messages = messagesOf(result);
        assertEquals(4, messages.size());
        // 归档行按 id 升序为基底
        assertEquals("user", messages.get(0).get("role"));
        assertEquals("hello", messages.get(0).get("content"));
        assertEquals("archive", messages.get(0).get("origin"));
        // reply_id 唯一来源是 Redis 顺序回填（仅 assistant；归档不盖戳，见设计文档 §15）
        assertNull(messages.get(0).get("reply_id"));
        // 摘要消息 → 压缩分隔条合成项（不是普通消息）
        assertEquals("compaction", messages.get(1).get("role"));
        assertEquals("compaction_summary", messages.get(1).get("type"));
        assertEquals("summary text", messages.get(1).get("content"));
        assertEquals("m2", messages.get(1).get("msg_id"));
        assertEquals(io.agentmanager.framework.util.TimeDisplay.format(TS), messages.get(1).get("created_at"));
        // m3 归档行权威（state 中同 id 节点被全会话归档集跳过）
        assertEquals("assistant", messages.get(2).get("role"));
        assertEquals("archive", messages.get(2).get("origin"));
        assertEquals("r-turn-1", messages.get(2).get("reply_id"));
        // m4 未归档尾部合入基底末尾
        assertEquals("tail", messages.get(3).get("content"));
        assertEquals("state", messages.get(3).get("origin"));
        assertNull(messages.get(3).get("reply_id"));
        assertFalse((Boolean) result.getBody().get("hasMore"));
        assertNull(result.getBody().get("nextBeforeId"));
        verify(sessionEventStore).findReplyIds("s1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mergedViewShouldPreservePreCompactionToolCallsFromArchive() throws Exception {
        // oa-1110-repro-fixes-design §2.2 读侧守卫：state 只剩压缩后窗口，压缩点之前的
        // tool_use/tool_result 由归档轨补齐时，merged 视图必须渲染出配对完整的 tool_calls
        // （复现报告：trace 20 次工具调用 vs history 15 次——写入侧修复后数量一致性依赖本守卫）
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.function.Function<io.agentscope.core.message.Msg,
                SessionMessageStore.MessageRecord> toRecord = msg -> {
            try {
                return new SessionMessageStore.MessageRecord(msg.getId(), "message",
                    msg.getRole().toString(), null, mapper.writeValueAsString(msg));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        var userRecord = toRecord.apply(io.agentscope.core.message.Msg.builder().id("m1")
            .role(io.agentscope.core.message.MsgRole.USER).textContent("生成PPT").build());
        var assistantRecord = toRecord.apply(io.agentscope.core.message.Msg.builder().id("m2")
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .content(new io.agentscope.core.message.ToolUseBlock(
                "call-1", "execute", java.util.Map.of("command", "ls"), null,
                java.util.Map.of(), io.agentscope.core.message.ToolCallState.FINISHED))
            .build());
        var toolRecord = toRecord.apply(io.agentscope.core.message.Msg.builder().id("m3")
            .role(io.agentscope.core.message.MsgRole.TOOL)
            .content(new io.agentscope.core.message.ToolResultBlock("call-1", "execute",
                List.of(io.agentscope.core.message.TextBlock.builder().text("file1\nfile2").build()),
                java.util.Map.of(), io.agentscope.core.message.ToolResultState.SUCCESS))
            .build());

        // state：压缩后窗口（摘要 + 尾部），m1/m2/m3 只存在于归档轨
        when(agentStateReader.loadStateData("s1")).thenReturn(
            "{\"session_id\":\"s1\",\"context\":["
                + "{\"id\":\"m9\",\"name\":\"__compaction_summary__\",\"role\":\"USER\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"summary\"}]},"
                + "{\"id\":\"m4\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"tail\"}]}]}");
        when(sessionMessageStore.findAllMsgIds("s1"))
            .thenReturn(java.util.Set.of("m1", "m2", "m3", "m9"));
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of(
            row(1, userRecord.msgId(), userRecord.kind(), userRecord.role(), null, userRecord.msgJson()),
            row(2, assistantRecord.msgId(), assistantRecord.kind(), assistantRecord.role(), null, assistantRecord.msgJson()),
            row(3, toolRecord.msgId(), toolRecord.kind(), toolRecord.role(), null, toolRecord.msgJson())));
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of());

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        var assistantWithCalls = messages.stream()
            .filter(m -> "assistant".equals(m.get("role")) && m.get("tool_calls") != null)
            .findFirst();
        assertTrue(assistantWithCalls.isPresent(),
            "压缩边界前的工具调用必须从归档轨渲染出 tool_calls：" + messages);
        var calls = (List<Map<String, Object>>) assistantWithCalls.get().get("tool_calls");
        assertEquals(1, calls.size());
        assertEquals("execute", calls.get(0).get("name"));
        assertEquals("file1\nfile2", calls.get(0).get("output"), "tool_result 必须配对进 output");
    }

    @Test
    void mergedViewShouldExposeArchivedTraceIdOnly() {
        when(agentStateReader.loadStateData("s1")).thenReturn(STATE_DATA);
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of("m1", "m3"));
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of(
            rowWithTrace(1, "m1", "message", "USER", null, "trace-user-turn", MSG_M1),
            rowWithTrace(2, "m3", "message", "ASSISTANT", null, "trace-assistant-turn", MSG_M3)));
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r-turn-1"));

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        // 归档行携带 trace_id（issue #205：消息 ↔ Jaeger 入口）
        assertEquals("trace-user-turn", messages.get(0).get("trace_id"));
        assertEquals("trace-assistant-turn", messages.get(1).get("trace_id"));
        // state-only 尾部消息没有归档 trace，不写键（前端按 "-" 展示）
        assertFalse(messages.get(2).containsKey("trace_id"));
    }

    @Test
    void paginationShouldComputeHasMoreAndNextBeforeId() {
        when(agentStateReader.loadStateData("s1")).thenReturn(STATE_DATA);
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of("m1", "m2", "m3"));
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of(
            row(1, "m1", "message", "USER", null, MSG_M1),
            row(2, "m2", "compaction_summary", "USER", null, MSG_M2_SUMMARY),
            row(3, "m3", "message", "ASSISTANT", null, MSG_M3)));
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r-turn-1"));

        // limit=2 → findPage 收到 limit+1=3；升序返回中最旧一条属于下一页
        var result = controller.threadHistory("s1", null, true, 2, null);

        verify(sessionMessageStore).findPage(eq("s1"), eq(null), eq(3));
        var messages = messagesOf(result);
        // 首页（beforeId=null）合入 state 独有尾部 m4；已归档节点经全会话归档集去重不重复
        assertEquals(3, messages.size());
        assertEquals("summary text", messages.get(0).get("content"));
        assertEquals("hi", messages.get(1).get("content"));
        assertEquals("tail", messages.get(2).get("content"));
        assertTrue((Boolean) result.getBody().get("hasMore"));
        assertEquals(2L, ((Number) result.getBody().get("nextBeforeId")).longValue());
    }

    @Test
    void deepPageShouldOnlyUseArchiveRows() {
        when(agentStateReader.loadStateData("s1")).thenReturn(STATE_DATA);
        when(sessionMessageStore.findPage(eq("s1"), eq(2L), anyInt())).thenReturn(List.of(
            row(1, "m1", "message", "USER", "r1", MSG_M1)));

        var result = controller.threadHistory("s1", null, true, 200, 2L);

        // 翻页不再合入 state 独有消息（m4），避免跨页重复；全会话归档集也无需查询
        var messages = messagesOf(result);
        assertEquals(1, messages.size());
        assertEquals("hello", messages.get(0).get("content"));
        verify(sessionMessageStore, never()).findAllMsgIds(anyString());
    }

    // ===== 回退路径 =====

    @Test
    void includeArchivedFalseShouldFallbackToStateOnly() {
        when(agentStateReader.loadStateData("s1")).thenReturn(STATE_DATA);

        var result = controller.threadHistory("s1", null, false, 200, null);

        verify(sessionMessageStore, never()).findPage(anyString(), any(), anyInt());
        verify(sessionMessageStore, never()).findAllMsgIds(anyString());
        var messages = messagesOf(result);
        assertEquals(2, messages.size());
        assertEquals("hi", messages.get(0).get("content"));
        assertEquals("tail", messages.get(1).get("content"));
        assertFalse((Boolean) result.getBody().get("hasMore"));
        assertNull(result.getBody().get("nextBeforeId"));
    }

    @Test
    void stateOnlyPathShouldRenderCompactionSummaryAsDivider() {
        // state-only 路径（归档关闭/includeArchived=false）下压缩摘要不得以 user 身份上屏
        when(agentStateReader.loadStateData("s1")).thenReturn("{\"session_id\":\"s1\",\"context\":["
            + "{\"id\":\"m1\",\"name\":\"__compaction_summary__\",\"role\":\"USER\","
            + "\"content\":[{\"type\":\"text\",\"text\":\"summary text\"}]},"
            + "{\"id\":\"m2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}]}");

        var result = controller.threadHistory("s1", null, false, 200, null);

        var messages = messagesOf(result);
        assertEquals(2, messages.size());
        assertEquals("compaction", messages.get(0).get("role"));
        assertEquals("compaction_summary", messages.get(0).get("type"));
        assertEquals("summary text", messages.get(0).get("content"));
        assertEquals("m1", messages.get(0).get("msg_id"));
        assertEquals("assistant", messages.get(1).get("role"));
    }

    @Test
    void legacySessionWithoutArchiveRowsShouldBehaveAsBefore() {
        when(agentStateReader.loadStateData("s1")).thenReturn(
            "{\"session_id\":\"s1\",\"context\":["
                + "{\"id\":\"m1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]},"
                + "{\"id\":\"m2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}]}");
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of());
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of());
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r1", "r2"));

        var result = controller.threadHistory("s1", null, true, 200, null);

        // 存量会话（无归档行）：消息来自 state、origin=state、reply_id 走既有顺序猜测兜底
        var messages = messagesOf(result);
        assertEquals(2, messages.size());
        assertEquals("state", messages.get(0).get("origin"));
        assertEquals("state", messages.get(1).get("origin"));
        assertEquals("r1", messages.get(1).get("reply_id"));
        assertFalse((Boolean) result.getBody().get("hasMore"));
    }

    @Test
    void archiveFailureShouldFallbackToStateOnly() {
        when(agentStateReader.loadStateData("s1")).thenReturn(STATE_DATA);
        when(sessionMessageStore.findPage(anyString(), any(), anyInt()))
            .thenThrow(new RuntimeException("db down"));

        var result = controller.threadHistory("s1", null, true, 200, null);

        // fail-soft：归档查询故障降级为仅 agent_state
        var messages = messagesOf(result);
        assertEquals(2, messages.size());
        assertEquals("hi", messages.get(0).get("content"));
        assertFalse((Boolean) result.getBody().get("hasMore"));
    }

    // ===== reply_id 按轮归属（一轮多条 assistant 不得错位） =====

    @Test
    void multiAssistantTurnShouldShareOneReplyId() {
        // ReAct 一轮可产生多条 assistant 消息，reply 索引一轮只有一个 id：
        // 同一轮的多条 assistant 必须共享 r1，下一轮才是 r2（文件卡片据此挂回）
        when(agentStateReader.loadStateData("s1")).thenReturn(
            "{\"session_id\":\"s1\",\"context\":["
                + "{\"id\":\"u1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"q1\"}]},"
                + "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"step1\"}]},"
                + "{\"id\":\"a2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"step2\"}]},"
                + "{\"id\":\"u2\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"q2\"}]},"
                + "{\"id\":\"a3\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"answer2\"}]}]}");
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of());
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of());
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r1", "r2"));

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        assertEquals("r1", messages.get(1).get("reply_id"));
        assertEquals("r1", messages.get(2).get("reply_id"));
        assertEquals("r2", messages.get(4).get("reply_id"));
    }

    @Test
    void userMetadataAnchorShouldFillReplyIdWithoutRedis() {
        // Redis 事件索引过期（findReplyIds 返回空）时，写入侧 user 消息 metadata 的
        // turn replyId 仍能把同轮 assistant 收敛到正确 reply_id
        when(agentStateReader.loadStateData("s1")).thenReturn(
            "{\"session_id\":\"s1\",\"context\":["
                + "{\"id\":\"u1\",\"role\":\"USER\",\"metadata\":{\"agent_turn_reply_id\":\"r-anchor\"},"
                + "\"content\":[{\"type\":\"text\",\"text\":\"q1\"}]},"
                + "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}]}");
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of());
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of());
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of());

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        assertEquals("r-anchor", messages.get(1).get("reply_id"));
        assertNull(messages.get(0).get("turn_reply_id"), "内部锚点字段不得外泄");
    }

    @Test
    void compactionOnlySegmentShouldNotConsumeReplyId() {
        // 压缩分隔条不是一轮：不能占用 reply id，否则后续 real turn 的 id 会整体前移
        when(agentStateReader.loadStateData("s1")).thenReturn("{\"session_id\":\"s1\",\"context\":["
            + "{\"id\":\"m1\",\"name\":\"__compaction_summary__\",\"role\":\"USER\","
            + "\"content\":[{\"type\":\"text\",\"text\":\"summary\"}]},"
            + "{\"id\":\"u1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"q1\"}]},"
            + "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"a1\"}]}]}");
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of());
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of());
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r1"));

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        assertEquals("compaction", messages.get(0).get("role"));
        assertEquals("r1", messages.get(2).get("reply_id"));
    }

    @Test
    void askingAssistantShouldEndSegmentSoConfirmResumeGetsNextReplyId() {
        // HITL 恢复段是本轮的新 reply（无新 user 消息）：ASKING assistant 之后必须切段，
        // 否则恢复段正文会被错误归到提问段的 reply_id，文件卡片无法对应
        when(agentStateReader.loadStateData("s1")).thenReturn(
            "{\"session_id\":\"s1\",\"context\":["
                + "{\"id\":\"u1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"q1\"}]},"
                + "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"metadata\":{"
                + "\"agentscope_confirm_request_reply_id\":\"r-ask\"},"
                + "\"content\":[{\"type\":\"text\",\"text\":\"请确认\"}]},"
                + "{\"id\":\"a2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"已执行\"}]}]}");
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of());
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of());
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r-ask", "r-resume"));

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        assertEquals("r-ask", messages.get(1).get("reply_id"));
        assertEquals("r-resume", messages.get(2).get("reply_id"));
        assertNull(messages.get(1).get("turn_reply_id"), "内部锚点字段不得外泄");
    }

    @Test
    void mergedViewShouldFilterSyntheticAndLegacyContinuationPrompts() {
        var legacyCont = "{\"id\":\"m-legacy\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\""
            + "Your previous response contained only thinking/reasoning but no actual output. "
            + "Please provide your actual response now — either a text answer or a tool call. "
            + "Do not repeat the thinking process.\"}]}";
        var syntheticCont = "{\"id\":\"m-syn\",\"role\":\"USER\",\"metadata\":{\"agentscope_synthetic\":true,\"kind\":\"continuation\"},"
            + "\"content\":[{\"type\":\"text\",\"text\":\"continue\"}]}";
        when(agentStateReader.loadStateData("s1")).thenReturn(
            "{\"session_id\":\"s1\",\"context\":["
                + MSG_M1 + "," + legacyCont + "," + syntheticCont + "," + MSG_M3 + "]}");
        when(sessionMessageStore.findAllMsgIds("s1")).thenReturn(java.util.Set.of("m1", "m-legacy"));
        when(sessionMessageStore.findPage(eq("s1"), eq(null), anyInt())).thenReturn(List.of(
            row(1, "m1", "message", "USER", null, MSG_M1),
            row(2, "m-legacy", "message", "USER", null, legacyCont)));
        when(sessionEventStore.findReplyIds("s1")).thenReturn(List.of("r1"));

        var messages = messagesOf(controller.threadHistory("s1", null, true, 200, null));

        assertEquals(2, messages.size());
        assertEquals("user", messages.get(0).get("role"));
        assertEquals("hello", messages.get(0).get("content"));
        assertEquals("assistant", messages.get(1).get("role"));
        assertEquals("r1", messages.get(1).get("reply_id"));
    }
}