package io.agentmanager.framework.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.controller.DebugApiController;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Issue855To874VerificationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void atomicMultiReplicaToggleAndZeroRuntimeDdl855And856(@TempDir Path tempDir) throws Exception {
        Path skillsDir = tempDir.resolve("skills");
        for (String name : List.of("skill-a", "skill-b")) {
            Path dir = skillsDir.resolve(name);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: test\n---\nbody\n");
        }
        Path wsA = tempDir.resolve("ws-a");
        Path wsB = tempDir.resolve("ws-b");
        Files.createDirectories(wsA);
        Files.createDirectories(wsB);

        Map<String, Set<String>> rows = new ConcurrentHashMap<>();
        AtomicInteger ddlCalls = new AtomicInteger();
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenAnswer(inv -> {
            Connection conn = mock(Connection.class);
            Statement stmt = mock(Statement.class);
            when(stmt.execute(anyString())).thenAnswer(si -> {
                if (si.getArgument(0, String.class).toUpperCase().contains("CREATE TABLE")) {
                    ddlCalls.incrementAndGet();
                }
                return true;
            });
            when(conn.createStatement()).thenReturn(stmt);
            when(conn.prepareStatement(anyString())).thenAnswer(pi -> {
                String sql = pi.getArgument(0, String.class);
                PreparedStatement ps = mock(PreparedStatement.class);
                String[] params = new String[4];
                Mockito.doAnswer(a -> {
                    params[a.getArgument(0, Integer.class)] = a.getArgument(1, String.class);
                    return null;
                }).when(ps).setString(anyInt(), anyString());
                if (sql.startsWith("SELECT")) {
                    when(ps.executeQuery()).thenAnswer(qi -> {
                        List<String> list = new ArrayList<>(rows.getOrDefault(params[1], Set.of()));
                        int[] cursor = {-1};
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.next()).thenAnswer(ni -> ++cursor[0] < list.size());
                        when(rs.getString(1)).thenAnswer(gi -> list.get(cursor[0]));
                        return rs;
                    });
                } else if (sql.startsWith("DELETE")) {
                    when(ps.executeUpdate()).thenAnswer(di -> {
                        Set<String> set = rows.get(params[1]);
                        if (set == null) return 0;
                        int removed = 0;
                        if (params[2] != null && set.remove(params[2])) removed++;
                        if (params[3] != null && set.remove(params[3])) removed++;
                        return removed;
                    });
                } else if (sql.startsWith("INSERT")) {
                    when(ps.executeUpdate()).thenAnswer(bi -> {
                        rows.computeIfAbsent(params[1], k -> ConcurrentHashMap.newKeySet()).add(params[2]);
                        return 1;
                    });
                }
                return ps;
            });
            return conn;
        });

        var propsA = new AgentManagerProperties(null, null, null, tempDir.toString(), wsA.toString(), null, null, null, null, null);
        var propsB = new AgentManagerProperties(null, null, null, tempDir.toString(), wsB.toString(), null, null, null, null, null);
        var podA = new SkillManageService(propsA, ds, null) {
            @Override public boolean isSkillsDirWritable() { return false; }
        };
        var podB = new SkillManageService(propsB, ds, null) {
            @Override public boolean isSkillsDirWritable() { return false; }
        };

        assertFalse(podA.toggleSkill("skill-a"));
        assertFalse(podB.toggleSkill("skill-b"));
        assertTrue(podA.getDisabledSet().contains("skill-a"));
        assertTrue(podA.getDisabledSet().contains("skill-b"));
        assertTrue(podB.getDisabledSet().contains("skill-a"));
        assertTrue(podB.getDisabledSet().contains("skill-b"));
        assertEquals(0, ddlCalls.get());
    }

    @Test
    void uploadSkillRejectsUnsafeFrontmatterName857(@TempDir Path tempDir) throws Exception {
        Path skillsDir = tempDir.resolve("skills");
        Path ws = tempDir.resolve("ws");
        Files.createDirectories(skillsDir);
        Files.createDirectories(ws);
        var props = new AgentManagerProperties(null, null, null, tempDir.toString(), ws.toString(), null, null, null, null, null);
        var svc = new SkillManageService(props, null, null);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("bad-skill/SKILL.md"));
            zos.write("---\nname: Q&A\ndescription: unsafe\n---\ncontent\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(IllegalArgumentException.class, () -> svc.uploadSkill(new ByteArrayInputStream(baos.toByteArray()), "bad.zip"));
    }

    @Test
    void stateDataParserHonorsStageProgressFlagAndDirectReturn858() throws Exception {
        String stateJson = String.format("""
            {
              "context": [
                  {
                    "role": "ASSISTANT",
                    "content": [{"type": "text", "text": "<stage>检索中</stage>普通正文<summary>已完成</summary>"}]
                  },
                  {
                    "role": "ASSISTANT",
                    "metadata": {"%s": "TOOL_RETURN_DIRECT"},
                    "content": [{"type": "text", "text": "<stage>raw-direct</stage>"}]
                  }
                ]
            }
            """, Msg.METADATA_GENERATE_REASON);
        var root = StateDataParser.findMessagesArray(stateJson);
        var stripped = StateDataParser.toRoleContentList(root, 500, true);
        assertEquals("普通正文", stripped.get(0).get("content"));
        assertEquals("<stage>raw-direct</stage>", stripped.get(1).get("content"));

        var untouched = StateDataParser.toRoleContentList(root, 500, false);
        assertEquals("<stage>检索中</stage>普通正文<summary>已完成</summary>", untouched.get(0).get("content"));
    }

    @Test
    void trackerSuppressesSummaryOnHitlAndStopAndFlushesUnclosedText859And861() {
        List<String> emittedTypes = new ArrayList<>();
        List<String> flushed = new ArrayList<>();
        var hitlTracker = new StageProgressTracker(
            "s1", "r1", (t, p) -> emittedTypes.add(t), null, d -> flushed.add(d.getDelta()));
        hitlTracker.process(new ToolCallStartEvent("r1", "tc1", "shell"));
        hitlTracker.process(new ModelCallEndEvent("r1", null));
        hitlTracker.process(new RequireUserConfirmEvent("r1", List.of(ToolUseBlock.builder().id("tc1").name("shell").input(Map.of()).build())));
        hitlTracker.process(new AgentEndEvent("r1"));
        assertTrue(emittedTypes.contains("stage_progress"));
        assertFalse(emittedTypes.contains("turn_progress_summary"));

        List<String> stopEmitted = new ArrayList<>();
        List<String> stopFlushed = new ArrayList<>();
        var stopTracker = new StageProgressTracker(
            "s2", "r2", (t, p) -> stopEmitted.add(t), null, d -> stopFlushed.add(d.getDelta()));
        stopTracker.process(new ToolCallStartEvent("r2", "tc2", "shell"));
        stopTracker.process(new ModelCallEndEvent("r2", null));
        assertNull(stopTracker.process(new TextBlockDeltaEvent("r2", "b1", "<stage>unclosed")));
        stopTracker.markStopped();
        stopTracker.process(new TextBlockEndEvent("r2", "b1"));
        stopTracker.process(new AgentEndEvent("r2"));
        assertFalse(stopEmitted.contains("turn_progress_summary"));
        assertEquals(List.of("<stage>unclosed"), stopFlushed);

        List<String> interruptedEmitted = new ArrayList<>();
        var interruptedTracker = new StageProgressTracker(
            "s3", "r3", (t, p) -> interruptedEmitted.add(t), null);
        interruptedTracker.process(new ToolCallStartEvent("r3", "tc3", "shell"));
        interruptedTracker.process(new ModelCallEndEvent("r3", null));
        var interruptedMsg = Msg.builder().role(MsgRole.ASSISTANT)
            .textContent("partial")
            .generateReason(GenerateReason.INTERRUPTED)
            .build();
        interruptedTracker.process(new io.agentscope.core.event.AgentResultEvent(interruptedMsg));
        interruptedTracker.process(new AgentEndEvent("r3"));
        assertTrue(interruptedEmitted.contains("stage_progress"));
        assertFalse(interruptedEmitted.contains("turn_progress_summary"));
    }

    @Test
    void parserAndTrackerHandleFencesDetailsCaseLengthAndLinearSpeed860() {
        String sample = "```html\n<stage>code</stage>\n<summary>code-sum</summary>\n```\n"
            + "<details><summary>展开详情</summary>body</details>\n"
            + "<STAGE>检索日志</STAGE>正文<Summary>已完成检索</Summary>";
        var parsed = StageProgressParser.parse(sample);
        assertEquals(List.of("检索日志"), parsed.stages());
        assertEquals("已完成检索", parsed.turnSummary());
        assertTrue(parsed.cleanText().contains("<stage>code</stage>"));
        assertTrue(parsed.cleanText().contains("<details><summary>展开详情</summary>body</details>"));
        assertTrue(parsed.cleanText().contains("正文"));

        String tooLong = "<stage>" + "a".repeat(161) + "</stage>ok";
        var longParsed = StageProgressParser.parse(tooLong);
        assertTrue(longParsed.stages().isEmpty());
        assertEquals(tooLong, longParsed.cleanText());

        StringBuilder evil = new StringBuilder();
        for (int i = 0; i < 15000; i++) {
            evil.append("<stage>");
        }
        long t0 = System.nanoTime();
        var evilParsed = StageProgressParser.parse(evil.toString());
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue(evilParsed.stages().isEmpty());
        assertTrue(elapsedMs < 1000, "linear scan took too long: " + elapsedMs + "ms");
    }

    @Test
    void sessionTitleSanitizeHandlesOrphanThinkAndFunctionTags862() {
        assertEquals("部署排查", SessionTitleService.sanitize("思考过程</think>部署排查"));
        assertEquals("修复结果", SessionTitleService.sanitize("a</thinking>b</thinking>修复结果"));
        assertEquals("日志分析", SessionTitleService.sanitize("<function name=\"read_log\">x</function>日志分析"));
        assertTrue(SessionTitleService.sanitize("标题<tool_call>foo").isEmpty());
    }

    @Test
    void middlewareStripsHistoricalStageTagsEvenWhenTurnDisabled871() {
        var mw = new StageProgressMiddleware();
        var sys = Msg.builder().role(MsgRole.SYSTEM).textContent("sys").build();
        var user = Msg.builder().role(MsgRole.USER).textContent("hi").build();
        var histAssistant = Msg.builder().role(MsgRole.ASSISTANT)
            .textContent("<stage>旧阶段</stage>历史回答<summary>旧总结</summary>").build();
        ReasoningInput[] captured = new ReasoningInput[1];
        var input = new ReasoningInput(List.of(sys, user, histAssistant), List.of(ToolSchema.builder().name("t").description("d").build()), null);
        mw.onReasoning(null, null, input, in -> {
            captured[0] = in;
            return Flux.empty();
        }).blockLast();
        assertNotNull(captured[0]);
        assertEquals("历史回答", captured[0].messages().get(2).getTextContent());
    }

    @Test
    void workspaceListSkipsSkillsCacheAndSymlinks872(@TempDir Path tempDir) throws Exception {
        Path wsBase = tempDir.resolve("ws-base");
        Path ws = wsBase.resolve(".agentscope/workspace");
        Files.createDirectories(ws.resolve(".skills-cache/s1"));
        Files.writeString(ws.resolve(".skills-cache/s1/SKILL.md"), "cached");
        Files.writeString(ws.resolve("hello.txt"), "world");
        Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "secret");
        Files.createSymbolicLink(ws.resolve("link.txt"), outside);

        var props = new AgentManagerProperties(null, null, null, tempDir.toString(), wsBase.toString(), null, null, null, null, null);
        var sandboxRuntime = mock(io.agentmanager.framework.service.SandboxRuntime.class);
        when(sandboxRuntime.enabled()).thenReturn(false);
        var ctrl = new DebugApiController(props, null, null, null, null, sandboxRuntime, null, null, null);
        var resp = ctrl.workspace();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) resp.get("files");
        List<String> paths = files.stream().map(f -> String.valueOf(f.get("path"))).toList();
        assertTrue(paths.contains("hello.txt"));
        assertFalse(paths.stream().anyMatch(p -> p.contains(".skills-cache")));
        assertFalse(paths.contains("link.txt"));
        assertEquals(false, resp.get("truncated"));
    }
}
