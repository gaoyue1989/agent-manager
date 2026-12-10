package io.agentmanager.framework.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.GuardConfig;
import io.agentmanager.framework.config.SkillStorageProperties;
import io.agentmanager.framework.controller.FileController;
import io.agentmanager.framework.guard.MissingToolCallGuardMiddleware;
import io.agentmanager.framework.guard.MissingToolJudgeClient;
import io.agentmanager.framework.guard.ModelOutputLoopGuardMiddleware;
import io.agentmanager.framework.guard.StreamingRepetitionDetector;
import io.agentmanager.framework.guard.ToolCallLoopGuardMiddleware;
import io.agentmanager.framework.sandbox.opensandbox.OpenSandbox;
import io.agentmanager.framework.redis.RedisConnectionFacade;
import io.agentmanager.framework.service.storage.FileStorage;
import io.agentmanager.framework.service.storage.S3SkillStore;
import io.agentmanager.framework.tool.FileTools;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.lettuce.core.cluster.api.sync.RedisClusterCommands;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class Issues942To975Batch4VerificationTest {

    @Test
    void skillStoragePropertiesMasksSecretsInToString943() {
        var props = new SkillStorageProperties("s3", "/staging", "v1", "http://minio", "AK_SECRET", "SK_SECRET", "b", "p", 5000, "merge");
        String str = props.toString();
        assertFalse(str.contains("AK_SECRET"));
        assertFalse(str.contains("SK_SECRET"));
        assertTrue(str.contains("***"));
    }

    @Test
    void packageVersionOrderingPreventsRollback960() {
        assertTrue(S3SkillSyncService.isOlderPackageVersion("v1", "v2"));
        assertTrue(S3SkillSyncService.isOlderPackageVersion("1.2.3", "1.10.0"));
        assertFalse(S3SkillSyncService.isOlderPackageVersion("v2", "v1"));
        assertFalse(S3SkillSyncService.isOlderPackageVersion("v2", "v2"));
    }

    @Test
    void toolCallLoopGuardResetsErrorCountAndExemptsPolling944() {
        var cfg = GuardConfig.LoopGuardConfig.defaults();
        var mw = new ToolCallLoopGuardMiddleware(cfg, null);
        var agent = mock(Agent.class);
        when(agent.getName()).thenReturn("a");
        var state = AgentState.builder().sessionId("s1").build();
        var ctx = RuntimeContext.builder().sessionId("s1").agentState(state).build();

        for (int i = 1; i <= 3; i++) {
            final String callId = "id-" + i;
            var tub = ToolUseBlock.builder().id(callId).name("bash").input(Map.of("cmd", "fail_" + i)).build();
            mw.onActing(agent, ctx, new ActingInput(List.of(tub)), in ->
                Flux.just(new ToolResultEndEvent("r", callId, "bash", ToolResultState.ERROR))).collectList().block();
        }
        var tub4 = ToolUseBlock.builder().id("id-4").name("bash").input(Map.of("cmd", "ok_4")).build();
        AtomicInteger executed4 = new AtomicInteger();
        mw.onActing(agent, ctx, new ActingInput(List.of(tub4)), in -> {
            executed4.incrementAndGet();
            return Flux.just(new ToolResultEndEvent("r", "id-4", "bash", ToolResultState.SUCCESS));
        }).collectList().block();
        assertEquals(0, executed4.get());

        var tub5 = ToolUseBlock.builder().id("id-5").name("bash").input(Map.of("cmd", "ok_5")).build();
        AtomicInteger executed5 = new AtomicInteger();
        mw.onActing(agent, ctx, new ActingInput(List.of(tub5)), in -> {
            executed5.incrementAndGet();
            return Flux.just(new ToolResultEndEvent("r", "id-5", "bash", ToolResultState.SUCCESS));
        }).collectList().block();
        assertEquals(1, executed5.get());

        for (int i = 1; i <= 5; i++) {
            final String pid = "p-" + i;
            var poll = ToolUseBlock.builder().id(pid).name("browser_snapshot").input(Map.of()).build();
            AtomicInteger pollExec = new AtomicInteger();
            mw.onActing(agent, ctx, new ActingInput(List.of(poll)), in -> {
                pollExec.incrementAndGet();
                return Flux.just(new ToolResultEndEvent("r", pid, "browser_snapshot", ToolResultState.SUCCESS));
            }).collectList().block();
            assertEquals(1, pollExec.get());
        }
    }

    @Test
    void streamingRepetitionDetectorMasksDigitsAndSkipsJson965() {
        var det = new StreamingRepetitionDetector(2048, 24, 128, 16, 128, 3, 5);
        StreamingRepetitionDetector.Detection hit = null;
        for (int i = 1; i <= 10; i++) {
            hit = det.feed("第 " + i + " 步正在检查集群节点健康状态。\n");
            if (hit != null) {
                break;
            }
        }
        assertNotNull(hit);
        assertEquals("sentence_repeat", hit.kind());

        var detJson = new StreamingRepetitionDetector(2048, 24, 128, 16, 128, 3, 5);
        StringBuilder json = new StringBuilder("[\n");
        for (int i = 1; i <= 8; i++) {
            json.append("  {\n    \"id\": ").append(i).append(",\n    \"healthStatus\": \"healthy\",\n    \"region\": \"cn-east\"\n  },\n");
        }
        json.append("]\n");
        assertNull(detJson.feed(json.toString()));
    }

    @Test
    void missingToolGuardSkipsAbortedLoopAndValidatesSuggestedTool962_963_964() {
        var cfg = new GuardConfig.MissingToolGuardConfig(
            true, "enforce", "https://api.siliconflow.cn/v1/systemone", "k", "Kev-4b",
            1000, 0.7, 0.65, 0.3, 2, true, 400, 4, 14);
        var judge = mock(MissingToolJudgeClient.class);
        var mw = new MissingToolCallGuardMiddleware(cfg, judge, null);
        var agent = mock(Agent.class);
        var ctx = RuntimeContext.builder().build();
        var tools = List.of(ToolSchema.builder().name("read_file").description("read").build());
        var input = new ReasoningInput(List.of(Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text("hi").build()).build()), tools, null);

        mw.onReasoning(agent, ctx, input, in -> Flux.just(
            new TextBlockDeltaEvent("r", "b", "partial"),
            new CustomEvent("guard.loop.aborted", Map.of("type", "text_repetition"))
        )).collectList().block();
        verifyNoInteractions(judge);

        assertEquals("read_file", MissingToolCallGuardMiddleware.validateSuggestedTool("read_file", tools));
        assertEquals("", MissingToolCallGuardMiddleware.validateSuggestedTool("evil_prompt_injection", tools));
    }

    @Test
    void judgeClientDoesNotLeakSemaphoreWhenUnsubscribed964() {
        var cfg = new GuardConfig.MissingToolGuardConfig(
            true, "enforce", "https://api.siliconflow.cn/v1/systemone", "", "Kev-4b",
            1000, 0.7, 0.65, 0.3, 2, true, 400, 1, 14);
        var client = new io.agentmanager.framework.guard.JevMissingToolJudgeClient(
            new GuardConfig(GuardConfig.LoopGuardConfig.defaults(), cfg));
        var req = new MissingToolJudgeClient.JudgeRequest("goal", List.of("t"), List.of(), "reply");
        Mono<MissingToolJudgeClient.JudgeResult> unsubscribed = client.evaluate(req);
        assertNotNull(unsubscribed);
        var res = client.evaluate(req).block();
        assertNotNull(res);
        assertNotEquals("concurrency_limit_exceeded", res.reason());
    }

    @Test
    void externalUrlExtractorCapsDeliverablesAndSanitizesMime966() {
        var items = new StringBuilder("{\"_deliverables\":[");
        for (int i = 0; i < 50; i++) {
            if (i > 0) items.append(',');
            items.append("{\"file_name\":\"f").append(i).append(".txt\",\"url\":\"https://cdn.example.com/p/").append(i).append(".txt\"}");
        }
        items.append("]}");
        var res = ExternalUrlArtifactExtractor.extract(items.toString(), List.of("https://cdn.example.com/"));
        assertEquals(20, res.size());

        var store = mock(FileAssetStore.class);
        var fileProps = mock(AgentManagerProperties.FileConfig.class);
        when(fileProps.externalUrlPrefixList()).thenReturn(List.of("https://cdn.example.com/"));
        var props = mock(AgentManagerProperties.class);
        when(props.file()).thenReturn(fileProps);
        var delivery = new FileDeliveryService(store, props);
        var opt = delivery.registerExternalUrl("alice", "a.txt", "https://cdn.example.com/p/1.txt", "text/plain\r\nX-Evil: 1", 10L);
        assertTrue(opt.isPresent());
        assertFalse(opt.get().mimeType().contains("\r"));
        assertFalse(opt.get().mimeType().contains("\n"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sandboxOutputAutoPresenterSharesSnapshotAcrossReplicasViaRedis967() throws Exception {
        var redisMap = new ConcurrentHashMap<String, String>();
        var cmds = mock(RedisClusterCommands.class);
        when(cmds.setex(anyString(), anyLong(), anyString())).thenAnswer(inv -> {
            redisMap.put(inv.getArgument(0), inv.getArgument(2));
            return "OK";
        });
        when(cmds.get(anyString())).thenAnswer(inv -> redisMap.get(inv.getArgument(0)));
        when(cmds.del(any(String[].class))).thenAnswer(inv -> {
            for (String k : (String[]) inv.getArgument(0)) {
                redisMap.remove(k);
            }
            return 1L;
        });
        var facade = mock(RedisConnectionFacade.class);
        when(facade.sync()).thenReturn(cmds);
        when(facade.key(anyString())).thenAnswer(inv -> "test:" + inv.getArgument(0));

        var fileProps = mock(AgentManagerProperties.FileConfig.class);
        when(fileProps.autoPresentOutputs()).thenReturn(true);
        when(fileProps.autoPresentOutputsDir()).thenReturn("outputs");
        when(fileProps.autoPresentMaxFilesPerTurn()).thenReturn(10);
        when(fileProps.presentMaxMb()).thenReturn(50);
        when(fileProps.storageType()).thenReturn("local");
        var props = mock(AgentManagerProperties.class);
        when(props.file()).thenReturn(fileProps);
        var assetStore = mock(FileAssetStore.class);
        var storage = mock(FileStorage.class);
        when(storage.writeBounded(anyString(), any(), anyLong(), anyString())).thenReturn(12L);

        var podA = new SandboxOutputAutoPresenter(assetStore, storage, props, facade);
        var podB = new SandboxOutputAutoPresenter(assetStore, storage, props, facade);

        var sandbox = mock(OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        when(sandbox.snapshotOutputsDir("outputs")).thenReturn(
            Map.of(),
            Map.of("outputs/pre-hitl.pdf", new OpenSandbox.OutputFileStamp(12L, 100L))
        );
        when(sandbox.statWorkspaceFile("outputs/pre-hitl.pdf")).thenReturn(12L);
        when(sandbox.openWorkspaceStream("outputs/pre-hitl.pdf")).thenReturn(new java.io.ByteArrayInputStream("hello world!".getBytes()));

        podA.recordTurnStart("sid-hitl", sandbox);
        podB.recordTurnStart("sid-hitl", sandbox);
        var delivered = podB.collectUnpresentedOutputs("sid-hitl", "alice");
        assertEquals(1, delivered.size());
        assertEquals("pre-hitl.pdf", delivered.get(0).fileName());
    }

    @Test
    void presentFilesEnforcesBatchCapUpFront968() {
        var fileProps = mock(AgentManagerProperties.FileConfig.class);
        when(fileProps.presentMaxMb()).thenReturn(50);
        var props = mock(AgentManagerProperties.class);
        when(props.file()).thenReturn(fileProps);
        var tools = new FileTools(mock(FileAssetStore.class), mock(FileStorage.class), props, null, null, null);
        var paths = new ArrayList<String>();
        for (int i = 0; i < 25; i++) {
            paths.add("../escape_" + i);
        }
        String res = tools.presentFiles(RuntimeContext.builder().build(), paths);
        assertTrue(res.contains("exceeds 20 files limit"));
    }

    @Test
    void fileControllerRangeFollowsRfc9110_969() {
        assertNull(FileController.parseSingleByteRange("bytes=0-10", 0));
        assertNull(FileController.parseSingleByteRange("bytes=+0-+9", 100));
        assertNull(FileController.parseSingleByteRange("bytes=0-10, 20-30", 100));
        assertNull(FileController.parseSingleByteRange("items=0-5", 100));
        assertArrayEquals(new long[]{0, 10}, FileController.parseSingleByteRange("bytes=0-10", 100));
    }

    @Test
    void modelOutputLoopGuardBuffersThinkingOnRetry963() {
        var cfg = GuardConfig.LoopGuardConfig.defaults();
        var mw = new ModelOutputLoopGuardMiddleware(cfg, null);
        var ctx = RuntimeContext.builder().build();
        AtomicInteger attempts = new AtomicInteger();
        var input = new ModelCallInput(List.of(), List.of(), io.agentscope.core.model.GenerateOptions.builder().build(), null);
        List<AgentEvent> events = mw.onModelCall(null, ctx, input, in -> {
            if (attempts.incrementAndGet() == 1) {
                return Flux.just(
                    new ThinkingBlockDeltaEvent("r1", "b1", "repeating thinking segment 1234567890 "),
                    new ThinkingBlockDeltaEvent("r1", "b1", "repeating thinking segment 1234567890 "),
                    new ThinkingBlockDeltaEvent("r1", "b1", "repeating thinking segment 1234567890 "),
                    new ThinkingBlockDeltaEvent("r1", "b1", "repeating thinking segment 1234567890 "),
                    new ThinkingBlockDeltaEvent("r1", "b1", "repeating thinking segment 1234567890 ")
                );
            }
            return Flux.just(
                new ThinkingBlockDeltaEvent("r2", "b2", "clean thought"),
                new TextBlockDeltaEvent("r2", "b2", "clean answer")
            );
        }).collectList().block();
        assertNotNull(events);
        assertEquals(2, attempts.get());
        String allThinking = events.stream()
            .filter(e -> e instanceof ThinkingBlockDeltaEvent)
            .map(e -> ((ThinkingBlockDeltaEvent) e).getDelta())
            .reduce("", String::concat);
        assertEquals("clean thought", allThinking);
    }
}
