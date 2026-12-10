package io.agentmanager.framework.service;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StateDataParserTest {

    private static final String STATE_DATA = """
        {"session_id":"s1","context":[
           {"id":"m1","role":"USER","content":[{"type":"text","text":"hello"}]},
           {"id":"m2","role":"ASSISTANT",
            "content":[{"type":"thinking","thinking":"internal"},{"type":"text","text":"hi"}]},
           {"id":"m3","role":"TOOL","content":[{"type":"tool_result","content":"result"}]}
         ]}
        """;

    @Test
    void findMessagesArrayShouldFindContext() {
        var arr = StateDataParser.findMessagesArray(STATE_DATA);
        assertNotNull(arr);
        assertTrue(arr.isArray());
        assertEquals(3, arr.size());
    }

    @Test
    void findMessagesArrayShouldReturnNullForBlank() {
        assertNull(StateDataParser.findMessagesArray(null));
        assertNull(StateDataParser.findMessagesArray("  "));
    }

    @Test
    void findMessagesArrayShouldSupportLegacyMessagesField() {
        var arr = StateDataParser.findMessagesArray("{\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}");
        assertNotNull(arr);
        assertEquals(1, arr.size());
    }

    @Test
    void extractContentTextShouldJoinTextBlocksAndSkipThinking() {
        var arr = StateDataParser.findMessagesArray(STATE_DATA);
        var assistant = arr.get(1);
        assertEquals("hi", StateDataParser.extractContentText(assistant));
    }

    @Test
    void extractContentTextShouldHandlePlainString() {
        var arr = StateDataParser.findMessagesArray("{\"context\":[{\"role\":\"user\",\"content\":\"plain\"}]}");
        assertEquals("plain", StateDataParser.extractContentText(arr.get(0)));
    }

    @Test
    void extractContentTextShouldHandlePartsFallback() {
        var arr = StateDataParser.findMessagesArray("{\"context\":[{\"role\":\"user\",\"parts\":[{\"text\":\"p1\"}]}]}");
        assertTrue(StateDataParser.extractContentText(arr.get(0)).contains("p1"));
    }

    @Test
    void extractRoleShouldLowercase() {
        var arr = StateDataParser.findMessagesArray(STATE_DATA);
        assertEquals("user", StateDataParser.extractRole(arr.get(0)));
        assertEquals("assistant", StateDataParser.extractRole(arr.get(1)));
    }

    @Test
    void toRoleContentListShouldSkipToolMessages() {
        var arr = StateDataParser.findMessagesArray(STATE_DATA);
        var list = StateDataParser.toRoleContentList(arr);
        assertEquals(2, list.size());
        // msg_id 透传（history 归档双源合并按 msg_id 对齐归档行，docs/session-history-archive-design.md）；
        // user 消息不写 blocks（文本与工具块交错只发生在 assistant 侧）
        assertEquals(Map.of("role", "user", "content", "hello", "msg_id", "m1"), list.get(0));
        assertEquals(Map.of("role", "assistant", "content", "hi", "msg_id", "m2",
            "blocks", List.of(Map.of("type", "text", "text", "hi"))), list.get(1));
    }

    @Test
    void toRoleContentListShouldExtractToolCalls() {
        var stateData = """
            {"context":[{"role":"assistant","content":[
                {"type":"text","text":"let me run it"},
                {"type":"tool_use","id":"call_abc","name":"execute",
                 "input":{"command":"python3 -c \\"print(6*7)\\"","timeout":5}}
            ]}]}
            """;
        var arr = StateDataParser.findMessagesArray(stateData);
        var list = StateDataParser.toRoleContentList(arr);

        assertEquals(1, list.size());
        @SuppressWarnings("unchecked")
        var calls = (java.util.List<Map<String, Object>>) list.get(0).get("tool_calls");
        assertNotNull(calls);
        assertEquals(1, calls.size());
        assertEquals("call_abc", calls.get(0).get("id"));
        assertEquals("execute", calls.get(0).get("name"));
        assertTrue(calls.get(0).get("input").toString().contains("python3"));
    }

    @Test
    void toolCallsShouldCarrySummaryForHistoryReplay() {
        // 历史回放与实时流对齐：SSE 的 tool_call_summary 会用「读取 xx」替换原始工具名，
        // history 的 tool_calls[] 同样携带 summary（MCP 展示名取末段），刷新后不再退回原始名
        var stateData = """
            {"context":[{"role":"assistant","content":[
                {"type":"tool_use","id":"call_mcp","name":"mcp__filesystem__read_file",
                 "input":{"path":"uploads/a.xlsx"}}
            ]}]}
            """;
        var list = StateDataParser.toRoleContentList(StateDataParser.findMessagesArray(stateData));

        @SuppressWarnings("unchecked")
        var call = ((java.util.List<Map<String, Object>>) list.get(0).get("tool_calls")).get(0);
        assertEquals("读取 uploads/a.xlsx", call.get("summary"));
        // 原始名保持不变（执行/展示语义仍以 name 为准）
        assertEquals("mcp__filesystem__read_file", call.get("name"));
    }

    @Test
    void toRoleContentListShouldHandleNull() {
        assertTrue(StateDataParser.toRoleContentList(null).isEmpty());
    }

    // ========== SDK 合成提醒过滤（后台子任务投递不得冒充 user 上屏） ==========

    @Test
    void toRoleContentListShouldDropSyntheticTaskDeliveryReminder() {
        // 形态取自 SubagentsMiddleware.buildDeliveryReminder：role=USER + name=system
        // + metadata.agentscope_synthetic=true，被持久化进 AgentState.context
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","name":"webui-s1","content":[{"type":"text","text":"发布服务"}]},
               {"id":"r1","role":"USER","name":"system",
                "metadata":{"agentscope_synthetic":true,"agentscope_reminder_kind":"task_delivery"},
                "content":[{"type":"text","text":"<system-reminder>1 background subagent task...</system-reminder>"}]},
               {"id":"a1","role":"ASSISTANT","content":[{"type":"text","text":"已完成"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(2, list.size(), "合成提醒被剔除，仅剩真实用户轮与助手回复");
        assertEquals("发布服务", list.get(0).get("content"));
        assertEquals("已完成", list.get(1).get("content"));
        assertTrue(list.stream().noneMatch(m -> "r1".equals(m.get("msg_id"))));
    }

    @Test
    void toRoleContentListShouldDropLegacySyntheticReminderByNameOnly() {
        // 老数据/元数据缺失形态：role=user + name=system 仍应剔除（框架用户消息 name 恒为 userId）
        var stateData = """
            {"context":[
               {"id":"r1","role":"user","name":"system",
                "content":[{"type":"text","text":"<system-reminder>todo</system-reminder>"}]}
             ]}
            """;
        assertTrue(StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData)).isEmpty());
    }

    @Test
    void toRoleContentListShouldKeepRealUserMessageEvenIfNamed() {
        // 真实用户消息 name=userId，不得被误剔
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","name":"webui-s1","content":[{"type":"text","text":"你好"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));
        assertEquals(1, list.size());
        assertEquals("你好", list.get(0).get("content"));
    }

    // ========== HITL 确认恢复控制消息过滤（不得冒充 user 上屏） ==========

    @Test
    void toRoleContentListShouldDropConfirmResumeControlMessage() {
        // 形态取证 AgentRuntimeService.buildResumeMsg：role=USER + name="user"
        // + metadata.agentscope_confirm_results，文案为「人工已批准…」，被持久化进 AgentState.context
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","name":"webui-s1","content":[{"type":"text","text":"请发布服务"}]},
               {"id":"x1","role":"USER","name":"user",
                "metadata":{"agentscope_confirm_results":[]},
                "content":[{"type":"text","text":"人工已批准上述工具调用，工具将立即执行。"}]},
               {"id":"a1","role":"ASSISTANT","content":[{"type":"text","text":"已发布"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(2, list.size(), "确认恢复控制消息被剔除，仅剩真实提问与助手回复");
        assertEquals("请发布服务", list.get(0).get("content"));
        assertEquals("已发布", list.get(1).get("content"));
        assertTrue(list.stream().noneMatch(m -> "x1".equals(m.get("msg_id"))));
    }

    @Test
    void isConfirmResumeShouldRequireMetadataKey() {
        var nf = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        var withMeta = nf.objectNode();
        withMeta.putObject("metadata").set("agentscope_confirm_results", nf.arrayNode());
        assertTrue(StateDataParser.isConfirmResume(withMeta));
        // 仅有相似文案、无 metadata 的真实用户消息不得被误判
        assertFalse(StateDataParser.isConfirmResume(
            nf.objectNode().put("role", "USER").put("content", "人工已批准上述工具调用")));
        assertFalse(StateDataParser.isConfirmResume(null));
    }

    @Test
    void userMessageShouldStripUploadHintsWhileAssistantKept() {
        // 形态取证 UploadWorkspaceInjector.buildContentBlocks：用户文本块 + 追加的上传提示块
        var userText = "帮我看看这个文件";
        var hint = UploadWorkspaceInjector.UPLOAD_SECTION_MARKER
            + "用户上传了文件（工作区相对路径）：\n- uploads/a.csv\n请用 read_file 处理。";
        var nf = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        var root = nf.objectNode();
        var arr = root.putArray("context");
        var user = arr.addObject();
        user.put("id", "u1");
        user.put("role", "USER");
        var uc = user.putArray("content");
        uc.addObject().put("type", "text").put("text", userText);
        uc.addObject().put("type", "text").put("text", hint);

        var list = StateDataParser.toRoleContentList(root.get("context"));

        assertEquals(1, list.size());
        assertEquals(userText, list.get(0).get("content"),
            "用户气泡不得拖着框架追加的文件路径提示");
    }

    // ========== 用户上传文件 id 透出（history 据此挂上传卡片） ==========

    @Test
    void userMessageShouldExposeFileIdsFromMetadata() {
        // 发送时 ChatStreamController 把 fileIds 写入用户消息 metadata（file_ids）
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","name":"webui-s1",
                "metadata":{"uiContextSessionId":"s1","file_ids":["f1","f2"]},
                "content":[{"type":"text","text":"看下这两个文件"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, list.size());
        assertEquals(List.of("f1", "f2"), list.get(0).get("file_ids"));
    }

    @Test
    void pureFileTurnShouldBeKeptWithEmptyContentAndFileIds() {
        // 纯文件轮（无文本）：content 剥离后为空，但带 file_ids 时不得被"空消息"剪掉
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","metadata":{"file_ids":["f9"]},
                "content":[{"type":"text","text":"\\n\\n---\\n## Uploaded Files\\n- uploads/a.csv"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, list.size(), "纯文件轮必须保留以便渲染上传卡片");
        assertEquals("", list.get(0).get("content"));
        assertEquals(List.of("f9"), list.get(0).get("file_ids"));
    }

    @Test
    void extractFileIdsShouldHandleMissingOrNonArray() {
        var nf = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        assertTrue(StateDataParser.extractFileIds(nf.objectNode()).isEmpty());
        var meta = nf.objectNode();
        meta.putObject("metadata").put("file_ids", "not-array");
        assertTrue(StateDataParser.extractFileIds(meta).isEmpty());
        assertTrue(StateDataParser.extractFileIds(null).isEmpty());
    }

    @Test
    void userMessageShouldStripInjectedSkillSectionWhileAssistantKept() {
        // 注入形态取证 SkillInjectionService：/Skill 替换为引用标记后追加整篇 SKILL.md
        var injected = "用[/Skill:pdf] 处理文件\n\n---\n## Referenced Skills\n"
            + "\n### Skill: pdf\n```\n# PDF 正文\n```\n\n---\n";
        var assistant = "好的\n\n---\n## Referenced Skills\n尾巴";
        var nf = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        var root = nf.objectNode();
        var arr = root.putArray("context");
        var user = arr.addObject();
        user.put("id", "u1");
        user.put("role", "USER");
        user.putArray("content").addObject().put("type", "text").put("text", injected);
        var asst = arr.addObject();
        asst.put("id", "a1");
        asst.put("role", "ASSISTANT");
        asst.putArray("content").addObject().put("type", "text").put("text", assistant);

        var list = StateDataParser.toRoleContentList(root.get("context"));

        assertEquals(2, list.size());
        assertEquals("用[/Skill:pdf] 处理文件", list.get(0).get("content"),
            "user 提问不得拖着整篇 SKILL.md（非用户输入）");
        // 注入只发生在用户消息：assistant 侧不做剥离
        assertEquals(assistant, list.get(1).get("content"));
    }

    @Test
    void compactionSummaryIsNotTreatedAsSyntheticReminder() {        // 压缩摘要是 role=USER + name=__compaction_summary__（无 synthetic 元数据），
        // 由 ThreadController 归档合并转 role=compaction，解析层不得误剔
        var stateData = """
            {"context":[
               {"id":"c1","role":"USER","name":"__compaction_summary__",
                "content":[{"type":"text","text":"Here is a summary of the conversation to date"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));
        assertEquals(1, list.size());
        assertEquals("__compaction_summary__", list.get(0).get("name"));
    }

    // ========== 纯图片直返消息保留（issue #492：content 无 text 块不得整条丢弃） ==========

    @Test
    void imageOnlyDirectReturnMessageShouldSurviveHistoryReplay() {
        // 直返轮完整四条消息形态（SDK buildReturnDirectResultMsg 产物）：
        // tool_result 被替换为占位句，真实 ImageBlock 在合成收尾 assistant 消息里，
        // content 无 text 块 → 现状被"空消息"剪掉，刷新后直返图片彻底消失
        var stateData = """
            {"context":[
               {"id":"m1","role":"USER","content":[{"type":"text","text":"draw chart"}]},
               {"id":"m2","role":"ASSISTANT","content":[
                  {"type":"tool_use","id":"call_img","name":"mcp__chart__render_png","input":{"id":"1"}}]},
               {"id":"m3","role":"TOOL","content":[
                  {"type":"tool_result","id":"call_img","state":"success",
                   "output":"Tool call completed. The result has been presented to the user as the final output of this turn."}]},
               {"id":"m4","role":"ASSISTANT","name":"chart-agent",
                "content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"aGVsbG8="}}],
                "metadata":{"_tool_return_direct":true,"agentscope_generate_reason":"TOOL_RETURN_DIRECT"}}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        // m3 为 TOOL 角色消息，本就被剪；保留 m1/m2/m4 三条
        assertEquals(3, list.size(), "直返收尾消息不得被剪掉");
        var direct = list.get(2);
        assertEquals("assistant", direct.get("role"));
        assertEquals("TOOL_RETURN_DIRECT", direct.get("generate_reason"));
        assertEquals(List.of(Map.of("type", "image", "media_type", "image/png", "data", "aGVsbG8=")),
            direct.get("blocks"));
    }

    @Test
    void urlImageDirectReturnMessageShouldCarryUrlBlock() {
        var stateData = """
            {"context":[
               {"id":"m4","role":"ASSISTANT",
                "content":[{"type":"image","source":{"type":"url","url":"https://e.com/a.png","mime_type":"image/png"}}],
                "metadata":{"agentscope_generate_reason":"TOOL_RETURN_DIRECT"}}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, list.size());
        assertEquals(List.of(Map.of("type", "image", "media_type", "image/png",
            "url", "https://e.com/a.png")), list.get(0).get("blocks"));
    }

    @Test
    void textAndImageDirectReturnBlocksShouldKeepContentOrder() {
        var stateData = """
            {"context":[
               {"id":"m4","role":"ASSISTANT",
                "content":[{"type":"text","text":"二维码如下"},
                           {"type":"image","source":{"type":"base64","media_type":"image/png","data":"aQ=="}}],
                "metadata":{"agentscope_generate_reason":"TOOL_RETURN_DIRECT"}}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, list.size());
        assertEquals("二维码如下", list.get(0).get("content"));
        assertEquals(List.of(
            Map.of("type", "text", "text", "二维码如下"),
            Map.of("type", "image", "media_type", "image/png", "data", "aQ==")),
            list.get(0).get("blocks"));
    }

    // ========== blocks 有序块序列（Debug Console 按真实发生顺序渲染的依据） ==========

    @Test
    void blocksShouldFollowContentBlockOrder() {
        // 模型一轮：思考 → 开场白 → 工具 → 工具 → 结论。content 字符串会把两个文本块拼在一起，
        // 块序只有 blocks 保留——前端据此把开场白留在工具步骤上方
        var stateData = """
            {"context":[{"role":"assistant","content":[
                {"type":"thinking","thinking":"先探测环境"},
                {"type":"text","text":"好的，我来连接远程机器。"},
                {"type":"tool_use","id":"call_a","name":"execute","input":{"command":"ssh a"}},
                {"type":"tool_use","id":"call_b","name":"execute","input":{"command":"ssh b"}},
                {"type":"text","text":"已配置完成。"}
            ]}]}
            """;
        var list = StateDataParser.toRoleContentList(StateDataParser.findMessagesArray(stateData));

        assertEquals(1, list.size());
        @SuppressWarnings("unchecked")
        var blocks = (java.util.List<Map<String, Object>>) list.get(0).get("blocks");
        assertNotNull(blocks);
        assertEquals(4, blocks.size(), "thinking 块不上屏，不占位");
        assertEquals("text", blocks.get(0).get("type"));
        assertEquals("好的，我来连接远程机器。", blocks.get(0).get("text"));
        assertEquals("tool", blocks.get(1).get("type"));
        assertEquals("call_a", blocks.get(1).get("id"));
        assertEquals("execute", blocks.get(1).get("name"));
        assertEquals("call_b", blocks.get(2).get("id"));
        assertEquals("已配置完成。", blocks.get(3).get("text"));
        // 既有键不受影响：content 仍是拼接后的全文，tool_calls 仍是完整列表
        assertEquals("好的，我来连接远程机器。\n已配置完成。", list.get(0).get("content"));
        @SuppressWarnings("unchecked")
        var calls = (java.util.List<Map<String, Object>>) list.get(0).get("tool_calls");
        assertEquals(2, calls.size());
        assertTrue(calls.get(0).get("input").toString().contains("ssh a"));
    }

    @Test
    void blocksShouldBeOmittedWhenContentIsNotAnArray() {
        // 旧格式字符串 content：没有块序可给，宁可不写该键，让前端退回「工具组在上」旧布局
        var list = StateDataParser.toRoleContentList(StateDataParser.findMessagesArray(
            "{\"context\":[{\"role\":\"assistant\",\"content\":\"纯文本回复\"}]}"));

        assertEquals(1, list.size());
        assertFalse(list.get(0).containsKey("blocks"));
        assertEquals("纯文本回复", list.get(0).get("content"));
    }

    @Test
    void blocksShouldSkipBlankTextAndToolResultBlocks() {
        // 空文本块不占位；tool_result 位于后续 TOOL 消息，结果仍由 tool_calls 承载
        var list = StateDataParser.toRoleContentList(StateDataParser.findMessagesArray("""
            {"context":[
              {"role":"ASSISTANT","content":[
                {"type":"text","text":"   "},
                {"type":"tool_use","id":"call_a","name":"execute","input":{}}]},
              {"role":"TOOL","content":[
                {"type":"tool_result","id":"call_a","output":[{"type":"text","text":"ok"}],"state":"success"}]}
            ]}
            """));

        @SuppressWarnings("unchecked")
        var blocks = (java.util.List<Map<String, Object>>) list.get(0).get("blocks");
        assertEquals(1, blocks.size());
        assertEquals("tool", blocks.get(0).get("type"));
        @SuppressWarnings("unchecked")
        var calls = (java.util.List<Map<String, Object>>) list.get(0).get("tool_calls");
        assertEquals("success", calls.get(0).get("state"));
        assertEquals("ok", calls.get(0).get("output"));
    }

    @Test
    void toRoleContentListShouldHandleEmpty() {
        assertTrue(StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray("{\"context\":[]}")).isEmpty());
    }

    // ========== 工具执行状态与结果输出（history 权威来源 = AgentState） ==========

    /** 含 tool_use + 配对 tool_result 的会话（形态取自线上 agent_state 实测） */
    private static final String TOOL_STATE_DATA = """
        {"session_id":"gw-3f20f08c5499","user_id":"webui-s1","context":[
           {"role":"USER","content":[{"type":"text","text":"发布服务"}]},
           {"role":"ASSISTANT","content":[
             {"type":"text","text":"开始执行"},
             {"type":"tool_use","id":"call_a","name":"list_images","input":{"x":1},"state":"allowed"}]},
           {"role":"TOOL","content":[
             {"type":"tool_result","id":"call_a","name":"list_images",
              "output":[{"type":"text","text":"images: [img1]"}],"state":"success"}]},
           {"role":"ASSISTANT","content":[
             {"type":"tool_use","id":"call_b","name":"publish_service","input":{"packageId":3},"state":"asking"}]}
         ]}
        """;

    @Test
    void toRoleContentListShouldMergeToolResultStateAndOutput() {
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(TOOL_STATE_DATA));

        @SuppressWarnings("unchecked")
        var call = ((java.util.List<Map<String, Object>>) list.get(1).get("tool_calls")).get(0);
        assertEquals("call_a", call.get("id"));
        // 结果状态优先于 tool_use 自身状态：allowed（已放行）→ success（已成功）
        assertEquals("success", call.get("state"));
        assertEquals("images: [img1]", call.get("output"));
        assertFalse(call.containsKey("output_truncated"), "未超限不应标记截断");
    }

    @Test
    void toolUseStateIsKeptWhenNoResultExists() {
        // 被 HITL 拦住的调用没有 tool_result：状态取 tool_use 自身的 asking
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(TOOL_STATE_DATA));

        @SuppressWarnings("unchecked")
        var call = ((java.util.List<Map<String, Object>>) list.get(2).get("tool_calls")).get(0);
        assertEquals("asking", call.get("state"));
        assertNull(call.get("output"));
    }

    private static String singleToolStateData(String output) {
        return """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c1","name":"read_file","input":{}}]},
               {"role":"TOOL","content":[{"type":"tool_result","id":"c1","name":"read_file",
                 "output":[{"type":"text","text":"%s"}],"state":"success"}]}
             ]}
            """.formatted(output);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstToolCall(String stateData, int limit) {
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData), limit);
        return ((java.util.List<Map<String, Object>>) list.get(0).get("tool_calls")).get(0);
    }

    @Test
    void toolOutputIsTruncatedAtConfiguredLimit() {
        var call = firstToolCall(singleToolStateData("x".repeat(50)), 10);

        assertEquals("x".repeat(10), call.get("output"));
        assertEquals(true, call.get("output_truncated"));
        assertEquals(50, call.get("output_full_length"), "完整长度供前端提示");
    }

    @Test
    void nonPositiveLimitDisablesTruncation() {
        var longOutput = "y".repeat(20);
        var call = firstToolCall(singleToolStateData(longOutput), 0);

        assertEquals(longOutput, call.get("output"));
        assertFalse(call.containsKey("output_truncated"));
    }

    @Test
    void extractOutputTextHandlesStringAndNonTextBlocks() {
        var arr = StateDataParser.findMessagesArray(singleToolStateData("zzzzz"));
        var result = arr.get(1).path("content").get(0);
        var resultOutput = result.get("output");

        // ContentBlock 数组：拼接 text 块
        assertEquals("zzzzz", StateDataParser.extractOutputText(resultOutput));
        // 纯字符串输出
        assertEquals("raw", StateDataParser.extractOutputText(
            com.fasterxml.jackson.databind.node.TextNode.valueOf("raw")));
        // null / 缺失 → 空串
        assertEquals("", StateDataParser.extractOutputText(null));
        // 无 text 块的数组：回落为紧凑 JSON，避免完全丢失结果形状
        var imageBlocks = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode()
            .add(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("type", "image").put("source", "s3://x"));
        assertTrue(StateDataParser.extractOutputText(imageBlocks).contains("image"));
    }

    @Test
    void extractAskingToolCallsShouldReadLastAssistantOnly() {
        var asking = StateDataParser.extractAskingToolCalls(
            StateDataParser.findMessagesArray(TOOL_STATE_DATA));

        assertEquals(1, asking.size(), "只有最后一条 assistant 的 asking 工具算挂起");
        assertEquals("call_b", asking.get(0).get("tool_call_id"));
        assertEquals("publish_service", asking.get(0).get("name"));
    }

    @Test
    void extractAskingToolCallsShouldCarryReplyIdFromMetadata() {
        var stateData = """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c9","name":"delete_service","input":{},
                 "state":"asking"}],
                "metadata":{"agentscope_confirm_request_reply_id":"reply-42"}}
             ]}
            """;
        var asking = StateDataParser.extractAskingToolCalls(StateDataParser.findMessagesArray(stateData));

        assertEquals(1, asking.size());
        assertEquals("reply-42", asking.get(0).get("reply_id"), "恢复所需的 replyId 必须一并带出");
    }

    @Test
    void extractAskingToolCallsShouldBeEmptyAfterApproval() {
        // 批准后 tool_use 提升为 allowed 且出现 tool_result → 不再有挂起项
        var stateData = """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c1","name":"publish_service","input":{},
                 "state":"allowed"}]},
               {"role":"TOOL","content":[{"type":"tool_result","id":"c1","name":"publish_service",
                 "output":[{"type":"text","text":"ok"}],"state":"success"}]}
             ]}
            """;
        assertTrue(StateDataParser.extractAskingToolCalls(
            StateDataParser.findMessagesArray(stateData)).isEmpty());
    }

    @Test
    void extractRuntimeIdentityShouldReturnGatewayKeys() {
        var identity = StateDataParser.extractRuntimeIdentity(TOOL_STATE_DATA);
        assertEquals("gw-3f20f08c5499", identity.get("session_id"));
        assertEquals("webui-s1", identity.get("user_id"), "userId 即 peer，恢复 RuntimeContext 需要它");
    }

    // ========== HITL 恢复 content 回填（fix: argument "content" is null） ==========

    /**
     * 提取出的 asking 条目必须是普通 Map（而非 JsonNode）：AgentStateReader 重建
     * ToolUseBlock 时用 instanceof Map 判断，JsonNode 会被丢成空 Map——恢复执行参数丢失。
     * 同时透传块上的 content 字符串，供重建块回填（ToolValidator 校验用）。
     */
    @Test
    void extractAskingToolCallsShouldReturnMapInputAndCarryContent() {
        var stateData = """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c1","name":"publish_service",
                 "input":{"packageId":166,"name":"demo"},"content":"{\\"packageId\\":166,\\"name\\":\\"demo\\"}",
                 "state":"asking"}],
                "metadata":{"agentscope_confirm_request_reply_id":"reply-1"}}
             ]}
            """;
        var asking = StateDataParser.extractAskingToolCalls(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, asking.size());
        var call = asking.get(0);
        assertTrue(call.get("input") instanceof Map<?, ?>, "input 必须是 Map 而非 JsonNode");
        @SuppressWarnings("unchecked")
        var input = (Map<String, Object>) call.get("input");
        assertEquals(166, input.get("packageId"), "重建块需要完好参数");
        assertEquals("demo", input.get("name"));
        assertEquals("{\"packageId\":166,\"name\":\"demo\"}", call.get("content"),
            "块上的 content 必须透传，供重建 ToolUseBlock 回填");
        assertEquals("reply-1", call.get("reply_id"));
    }

    /** content 缺失/null（老数据形态）时不含 content 键，重建侧回落 input 序列化 */
    @Test
    void extractAskingToolCallsShouldOmitContentWhenAbsent() {
        var stateData = """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c1","name":"publish_service",
                 "input":{"packageId":166},"state":"asking"}]}
             ]}
            """;
        var asking = StateDataParser.extractAskingToolCalls(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, asking.size());
        assertFalse(asking.get(0).containsKey("content"));
        assertTrue(asking.get(0).get("input") instanceof Map<?, ?>);
        assertEquals(166, ((Map<?, ?>) asking.get(0).get("input")).get("packageId"));
    }

    /** toJsonString：Map → JSON 字符串；null → null（fail-soft 契约） */
    @Test
    void toJsonStringShouldSerializeMapOrNull() {
        assertEquals("{\"packageId\":166}",
            StateDataParser.toJsonString(Map.of("packageId", 166)));
        assertNull(StateDataParser.toJsonString(null));
    }

    @Test
    void extractRuntimeIdentityShouldBeEmptyForBlankInput() {
        assertEquals("", StateDataParser.extractRuntimeIdentity(null).get("session_id"));
        assertEquals("", StateDataParser.extractRuntimeIdentity("").get("user_id"));
    }

    // ========== 敏感值遮掩（P1-1：output 落 history 前的文本级遮掩） ==========

    @Test
    void maskShouldRedactSensitiveKeyValuePairs() {
        // 线上实测形态：get_service_status 的 output 里 LLM_API_KEY 明文
        // （值已脱敏为全零占位，仅保留 tp- 前缀与 51 位长度，确保仍能命中凭据字符集分支）
        assertEquals("LLM_API_KEY: " + StateDataParser.MASKED,
            StateDataParser.maskSensitiveText("LLM_API_KEY: tp-000000000000000000000000000000000000000000000000"));
        assertEquals("\"CHECKPOINT_PASSWORD\": " + StateDataParser.MASKED,
            StateDataParser.maskSensitiveText("\"CHECKPOINT_PASSWORD\": \"OafPlatform2026\""));
        assertEquals("api_key = " + StateDataParser.MASKED,
            StateDataParser.maskSensitiveText("api_key = sk-abc123XYZdef456"));
        // 值后的标点不属于凭据字符集，允许残留（不含敏感信息）
        assertEquals("数据库密码： " + StateDataParser.MASKED + "!",
            StateDataParser.maskSensitiveText("数据库密码： MyS3cret!"));
    }

    @Test
    void maskShouldRedactPlatformTokensAndBearer() {
        // 平台 token 形态（无键名提示也要遮）
        assertEquals(StateDataParser.MASKED,
            StateDataParser.maskSensitiveText("tp-000000000000000000000000000000000000000000000000"));
        // Bearer 凭据保留前缀
        assertEquals("Bearer " + StateDataParser.MASKED,
            StateDataParser.maskSensitiveText("Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig"));
    }

    @Test
    void maskShouldKeepUsageNumbersAndNormalText() {
        // 纯数字（token 用量统计）不遮：避免破坏 usage 类正常输出
        var usage = "totalTokens: 21666, inputTokens: 21443";
        assertEquals(usage, StateDataParser.maskSensitiveText(usage));
        // 普通文本与短值不动
        assertEquals("images: [img1]", StateDataParser.maskSensitiveText("images: [img1]"));
        assertEquals("k8sName: oaf-demo", StateDataParser.maskSensitiveText("k8sName: oaf-demo"));
        assertEquals("", StateDataParser.maskSensitiveText(""));
        assertNull(StateDataParser.maskSensitiveText(null));
    }

    @Test
    void toolOutputIsMaskedBeforeTruncation() {
        // 遮掩先于截断：即使截断窗口恰好覆盖敏感片段，落库内容也是遮掩后的
        var secret = "LLM_API_KEY: tp-abcdefghijklmnop1234567890abcdef";
        var stateData = """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c1","name":"get_service_status","input":{}}]},
               {"role":"TOOL","content":[{"type":"tool_result","id":"c1","name":"get_service_status",
                 "output":[{"type":"text","text":"%s ...tail"}],"state":"success"}]}
             ]}
            """.formatted(secret);

        var call = firstToolCall(stateData, 30);

        var out = (String) call.get("output");
        assertFalse(out.contains("tp-abcdefghijklmnop"), "截断后的内容不得含明文 token");
        assertTrue(out.contains(StateDataParser.MASKED));
    }

    @Test
    void maskSensitiveTextBoundedRedactsSecretAcrossTruncationBoundary() {
        var input = "prefix_text_12345 api_key=sk-SecretToken9876543210 tail";
        var out = StateDataParser.maskSensitiveTextBounded(input, 30);
        assertFalse(out.contains("sk-Secret"), out);
        assertTrue(out.contains("api_key="), out);
        assertTrue(out.length() <= 30);
    }

    @Test
    void largeBase64ToolOutputDoesNotTriggerRegexBacktracking() {
        var base64Chunk = "UEsDBAoAAAAA".repeat(200_000);
        var stateData = """
            {"context":[
               {"role":"ASSISTANT","content":[{"type":"tool_use","id":"c1","name":"read_file","input":{}}]},
               {"role":"TOOL","content":[{"type":"tool_result","id":"c1","name":"read_file",
                 "output":[{"type":"text","text":"%s"}],"state":"success"}]}
             ]}
            """.formatted(base64Chunk);

        long startNs = System.nanoTime();
        var call = firstToolCall(stateData, 8000);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertEquals(8000, ((String) call.get("output")).length());
        assertEquals(true, call.get("output_truncated"));
        assertEquals(base64Chunk.length(), call.get("output_full_length"));
        assertTrue(elapsedMs < 3000, "elapsedMs=" + elapsedMs);
    }

    @Test
    void maskSensitiveTextRedactsLongKeyNamesAndBoundedWindowBoundary() {
        var longPrefix = "CI_GITHUB_ACTIONS_DEPLOY_BOT_ORGANIZATION_WIDE_PERSONAL_ACCESS_TOKEN=ghp_AAAABBBBCCCCDDDD1234";
        var longSuffix = "password_for_the_legacy_payment_gateway_integration_service_account_v2=Sup3rS3cretValue";
        var longJson = "{\"spring_datasource_hikari_primary_cluster_readwrite_connection_password\": \"Pa55w0rdLong\"}";

        assertEquals(
            "CI_GITHUB_ACTIONS_DEPLOY_BOT_ORGANIZATION_WIDE_PERSONAL_ACCESS_TOKEN=" + StateDataParser.MASKED,
            StateDataParser.maskSensitiveText(longPrefix));
        assertEquals(
            "password_for_the_legacy_payment_gateway_integration_service_account_v2=" + StateDataParser.MASKED,
            StateDataParser.maskSensitiveText(longSuffix));
        assertEquals(
            "{\"spring_datasource_hikari_primary_cluster_readwrite_connection_password\": " + StateDataParser.MASKED + "}",
            StateDataParser.maskSensitiveText(longJson));
        assertFalse(StateDataParser.maskSensitiveTextBounded(longPrefix, 500).contains("ghp_AAAA"));

        var boundaryInput = "token=" + "A".repeat(400) + " " + "x".repeat(333) + " password=S3CRET7TAILPART99";
        var bounded = StateDataParser.maskSensitiveTextBounded(boundaryInput, 500);
        assertFalse(bounded.contains("S3CRET7"), bounded);
        assertTrue(bounded.contains("password=" + StateDataParser.MASKED), bounded);
    }

    @Test
    void unboundedMaskSensitiveTextStaysLinearOnLargeBase64() {
        var base64Chunk = "UEsDBAoAAAAA".repeat(200_000);
        long startNs = System.nanoTime();
        var out = StateDataParser.maskSensitiveText(base64Chunk);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertEquals(base64Chunk.length(), out.length());
        assertTrue(elapsedMs < 3000, "elapsedMs=" + elapsedMs);
    }

    // ========== 用户停止（POST /threads/{sid}/stop）的历史展示 ==========

    @Test
    void interruptedRecoveryMessageShouldBeLocalizedAndMarkedStopped() {
        // SDK 的 interrupt 恢复消息：generateReason=INTERRUPTED（metadata 持久化在 state_data）
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","content":[{"type":"text","text":"跑个长任务"}]},
               {"id":"a1","role":"ASSISTANT",
                "metadata":{"agentscope_generate_reason":"INTERRUPTED"},
                "content":[{"type":"text","text":"I noticed that you have interrupted me. What can I do for you?"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(2, list.size());
        assertEquals(Boolean.TRUE, list.get(1).get("stopped"));
        assertTrue(((String) list.get(1).get("content")).contains("已被用户停止"),
            "恢复话术被本地化，不把 SDK 提示直接上屏");
    }

    @Test
    void normalAssistantMessageShouldNotBeMarkedStopped() {
        var stateData = """
            {"context":[
               {"id":"a1","role":"ASSISTANT","content":[{"type":"text","text":"正常完成"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(1, list.size());
        assertFalse(list.get(0).containsKey("stopped"));
        assertFalse(list.get(0).containsKey("generate_reason"));
    }

    @Test
    void directReturnClosingMessageShouldCarryGenerateReason() {
        var stateData = """
            {"context":[
               {"id":"u1","role":"USER","content":[{"type":"text","text":"确认订单"}]},
               {"id":"a1","role":"ASSISTANT",
                "content":[{"type":"tool_use","id":"c1","name":"mcp__order__render_confirm_card","input":{}}]},
               {"id":"t1","role":"TOOL","content":[{"type":"tool_result","id":"c1","state":"success",
                "output":[{"type":"text","text":"Tool call completed. The result has been presented to the user as the final output of this turn."}]}]},
               {"id":"a2","role":"ASSISTANT",
                "metadata":{"agentscope_generate_reason":"TOOL_RETURN_DIRECT","_tool_return_direct":true},
                "content":[{"type":"text","text":"{\\"title\\":\\"确认订单\\"}"}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals(3, list.size());
        var closing = list.get(2);
        assertEquals("assistant", closing.get("role"));
        assertEquals("{\"title\":\"确认订单\"}", closing.get("content"));
        assertEquals("TOOL_RETURN_DIRECT", closing.get("generate_reason"));
        assertFalse(closing.containsKey("stopped"));
        assertFalse(list.get(1).containsKey("generate_reason"));
    }

    @Test
    void interruptedRecoveryMessageShouldAlsoCarryGenerateReason() {
        var stateData = """
            {"context":[
               {"id":"a1","role":"ASSISTANT",
                "metadata":{"agentscope_generate_reason":"INTERRUPTED"},
                "content":[{"type":"text","text":"I noticed that you have interrupted me."}]}
             ]}
            """;
        var list = StateDataParser.toRoleContentList(
            StateDataParser.findMessagesArray(stateData));

        assertEquals("INTERRUPTED", list.get(0).get("generate_reason"));
    }
}
