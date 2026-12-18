package io.agentmanager.framework.controller;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.AguiProperties;
import io.agentmanager.framework.connector.ConnectorDefinition;
import io.agentmanager.framework.connector.ConnectorMaterial;
import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentmanager.framework.connector.DynamicConnectorService;
import io.agentmanager.framework.service.ConnectorToolFilterMiddleware;
import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.ModelCatalog;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionEventStore;
import io.agentmanager.framework.service.SessionEventTailer;
import io.agentmanager.framework.service.SessionTitleService;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.SkillFilterMiddleware;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.ToolFilterMiddleware;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentmanager.framework.service.TurnStopWatcher;
import io.agentmanager.framework.service.UploadWorkspaceInjector;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AguiRunControllerParityTest {

    private AguiRunController controller;
    private AgentRuntimeService runtimeService;
    private TurnLeaseStore turnLeaseStore;
    private SessionEventStore eventStore;
    private SessionUserStore sessionUserStore;
    private SkillInjectionService skillInjectionService;
    private ModelCatalog modelCatalog;
    private SessionTitleService sessionTitleService;
    private UploadWorkspaceInjector workspaceInjector;
    private SandboxRuntime sandboxRuntime;
    private FileAssetStore fileAssetStore;
    private TurnStopWatcher turnStopWatcher;
    private HarnessAgent agent;
    private ChatUiChannel chatChannel;
    private McpToolRegistrar mcpToolRegistrar;
    private io.agentmanager.framework.service.RemoteConfirmBridge remoteConfirmBridge;

    @BeforeEach
    void setUp() {
        runtimeService = mock(AgentRuntimeService.class);
        turnLeaseStore = mock(TurnLeaseStore.class);
        eventStore = mock(SessionEventStore.class);
        sessionUserStore = mock(SessionUserStore.class);
        skillInjectionService = mock(SkillInjectionService.class);
        modelCatalog = mock(ModelCatalog.class);
        sessionTitleService = mock(SessionTitleService.class);
        workspaceInjector = mock(UploadWorkspaceInjector.class);
        sandboxRuntime = mock(SandboxRuntime.class);
        fileAssetStore = mock(FileAssetStore.class);
        turnStopWatcher = mock(TurnStopWatcher.class);
        agent = mock(HarnessAgent.class);
        chatChannel = mock(ChatUiChannel.class);

        lenient().when(chatChannel.channelId()).thenReturn("chatui");
        lenient().when(turnLeaseStore.renewInterval()).thenReturn(Duration.ofSeconds(20));
        lenient().when(turnLeaseStore.ttl()).thenReturn(Duration.ofSeconds(60));
        when(runtimeService.findPendingConfirm(anyString())).thenReturn(null);
        when(eventStore.append(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        when(eventStore.findMaxSeq(anyString())).thenReturn(0);
        when(eventStore.findLatest(anyString())).thenReturn(null);
        when(eventStore.queryAfter(anyString(), anyString(), anyInt())).thenReturn(Flux.empty());
        when(skillInjectionService.injectSkillReferences(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(skillInjectionService.injectSkillReferences(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));

        var eventBus = new SessionEventBus(eventStore, Duration.ofMillis(100), Duration.ofMinutes(5), 64);
        var props = new AgentManagerProperties(
            mock(AgentManagerProperties.LLMConfig.class),
            mock(AgentManagerProperties.ServerConfig.class),
            mock(AgentManagerProperties.CheckpointConfig.class),
            "/test", "",
            mock(AgentManagerProperties.CleanupConfig.class),
            mock(AgentManagerProperties.FileConfig.class),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults());
        var codec = new AguiEventCodec(new AguiProperties(true, true, true, true, false));

        mcpToolRegistrar = mock(McpToolRegistrar.class);
        remoteConfirmBridge = mock(io.agentmanager.framework.service.RemoteConfirmBridge.class);
        controller = new AguiRunController(runtimeService, turnLeaseStore, eventBus,
            mock(SessionEventTailer.class), sessionUserStore, skillInjectionService,
            mcpToolRegistrar, codec, props);
        ReflectionTestUtils.setField(controller, "remoteConfirmBridge", remoteConfirmBridge);

        ReflectionTestUtils.setField(controller, "modelCatalog", modelCatalog);
        ReflectionTestUtils.setField(controller, "sessionTitleService", sessionTitleService);
        ReflectionTestUtils.setField(controller, "workspaceInjector", workspaceInjector);
        ReflectionTestUtils.setField(controller, "sandboxRuntime", sandboxRuntime);
        ReflectionTestUtils.setField(controller, "fileAssetStore", fileAssetStore);
        ReflectionTestUtils.setField(controller, "turnStopWatcher", turnStopWatcher);
    }

    @Test
    void runsShouldRejectInvalidModelViaForwardedProps() {
        when(modelCatalog.validateSelectable("bad-model")).thenReturn("model_not_found");

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest("t-model-1", "r-1",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")),
                    null, Map.of("model", "bad-model"), null, null, null, null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("model_not_found")));
    }

    @Test
    void runsShouldBindModelInjectFilesAndPassSkillsAndToolsMetadata() {
        var threadId = "t-parity-1";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-1");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-1")));
        when(modelCatalog.validateSelectable("m-fast")).thenReturn(null);
        when(sandboxRuntime.enabled()).thenReturn(false);
        when(workspaceInjector.assignWorkspacePaths(eq(List.of("f-1")), eq("u-1"), eq(threadId)))
            .thenReturn(List.of("f-1"));
        when(workspaceInjector.buildContentBlocks(eq(List.of("f-1")), eq("analyze"), eq("u-1")))
            .thenReturn(List.of(TextBlock.builder().text("analyze").build()));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-1",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "analyze")),
                    null,
                    Map.of(
                        "model", "m-fast",
                        "fileIds", List.of("f-1"),
                        "skills", List.of("refund"),
                        "tools", List.of("echo")),
                    null, null, null, null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        verify(sessionUserStore).upsertModel(threadId, "m-fast");
        verify(sessionTitleService).generateAsync(threadId, "analyze", "u-1");
        verify(workspaceInjector).injectToWorkspace("f-1", threadId);

        var captor = ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        var msg = captor.getValue().messages().get(0);
        assertEquals(List.of("refund"), msg.getMetadata().get(SkillFilterMiddleware.METADATA_SKILLS_KEY));
        assertEquals(List.of("echo"), msg.getMetadata().get(ToolFilterMiddleware.METADATA_TOOLS_KEY));
        assertEquals(List.of("f-1"), msg.getMetadata().get(UploadWorkspaceInjector.METADATA_FILE_IDS));
    }

    @Test
    void runsShouldHonorForwardedPrefixAndLinkFileAssetOnFileReady() {
        var threadId = "t-file-1";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-f");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) new ToolCallStartEvent("r-f", "tc-1", "present_file"),
                (AgentEvent) new ToolResultTextDeltaEvent("r-f", "tc-1", "present_file",
                    "{\"file_id\":\"file-123\",\"file_name\":\"report.txt\",\"mime_type\":\"text/plain\",\"size\":42}"),
                (AgentEvent) new ToolResultEndEvent("r-f", "tc-1", "present_file", io.agentscope.core.message.ToolResultState.SUCCESS),
                (AgentEvent) new AgentEndEvent("r-f")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-f",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "export")),
                    null),
                "u-1", "/agent/demo", new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null
            && f.data().contains("file_ready")
            && f.data().contains("/agent/demo/files/file-123")));
        verify(fileAssetStore).updateReplyId("file-123", "r-f");
        verify(fileAssetStore).updateSessionId("file-123", threadId);
    }

    @Test
    void runsShouldEmitCancelledControlFrameWhenStopped() {
        var threadId = "t-stop-1";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-s");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(turnStopWatcher.isStopRequested("r-stop")).thenReturn(true);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-stop")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-stop",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "long task")),
                    null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null
            && f.data().contains("platform.control")
            && f.data().contains("cancelled")));
        verify(turnStopWatcher).register(threadId, "r-stop");
        verify(turnStopWatcher, org.mockito.Mockito.timeout(2000).atLeastOnce()).unregister(threadId, "r-stop");
    }

    @Test
    void runsShouldEmitMcpAppUiCustomFrameWhenToolHasUiMeta() {
        var threadId = "t-mcp-ui-1";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-ui");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(mcpToolRegistrar.resolveToolCallMeta("mcp__forms__show_card"))
            .thenReturn(new McpToolRegistrar.ToolCallMeta("ui://forms/card.html", "forms", false));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(
                (AgentEvent) new ToolCallStartEvent("r-ui", "tc-ui-1", "mcp__forms__show_card"),
                (AgentEvent) new AgentEndEvent("r-ui")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-ui",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "show form")), null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null
            && f.data().contains("mcp_app_ui")
            && f.data().contains("ui://forms/card.html")));
    }

    @Test
    void runsShouldIsolateRemoteForwardedEventsIntoCustomRemoteAgentEvent() {
        var threadId = "t-remote-1";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-rem");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        var remoteDelta = new io.agentscope.core.event.TextBlockDeltaEvent("r-sub", "b1", "remote output");
        ReflectionTestUtils.setField(remoteDelta, "source", "billing-agent");
        var remoteEnd = new AgentEndEvent("r-sub");
        ReflectionTestUtils.setField(remoteEnd, "source", "billing-agent");
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(remoteDelta, remoteEnd, new AgentEndEvent("r-lead")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-lead",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "call billing")), null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null
            && f.data().contains("remote_agent_event")
            && f.data().contains("billing-agent")));
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("RUN_FINISHED")));
    }

    @Test
    void resumeRunsShouldRouteRemoteConfirmKeyToRemoteConfirmBridge() {
        var threadId = "t-remote-hitl-1";
        when(remoteConfirmBridge.routeDecision(eq(threadId), eq("task:tk-99"), anyList()))
            .thenReturn(Map.of("type", "confirm_routed", "task_id", "tk-99"));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-rh", null,
                    List.of(new AguiRunController.AguiResumeDTO(
                        "task:tk-99:call-7", "resolved",
                        Map.of("approved", true)))),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        verify(remoteConfirmBridge).routeDecision(eq(threadId), eq("task:tk-99"), anyList());
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("confirm_routed")));
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("RUN_FINISHED")));
    }

    @Test
    void runsShouldAutoCaptureWhitelistedExternalUrlAndDeduplicate() {
        var threadId = "t-auto-url-1";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-auto");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);

        var fileConfig = mock(io.agentmanager.framework.config.AgentManagerProperties.FileConfig.class);
        when(fileConfig.externalUrlPrefixList()).thenReturn(List.of("http://platform-backend.agent-platform.svc:8080/api/v1/packages/"));
        var mockProps = mock(io.agentmanager.framework.config.AgentManagerProperties.class);
        when(mockProps.file()).thenReturn(fileConfig);
        var assetStore = mock(io.agentmanager.framework.service.FileAssetStore.class);
        var url = "http://platform-backend.agent-platform.svc:8080/api/v1/packages/pkg-agui/download";
        var existing = new io.agentmanager.framework.service.FileAssetStore.FileAsset(
            "fid-agui-1", "u-1", null, null, "agent-pkg.zip", "agent-pkg.zip",
            "application/zip", 1024L, "external", url, "generated", "injected", java.time.LocalDateTime.now());
        when(assetStore.findByStorage("external", url)).thenReturn(java.util.Optional.of(existing));
        ReflectionTestUtils.setField(controller, "fileAssetStore", assetStore);
        ReflectionTestUtils.setField(controller, "cachedFileDelivery",
            new io.agentmanager.framework.service.FileDeliveryService(assetStore, mockProps));

        var s1 = new io.agentscope.core.event.ToolCallStartEvent("r-au", "c-1", "create_oaf_zip");
        var d1 = new io.agentscope.core.event.ToolResultTextDeltaEvent("r-au", "c-1", "create_oaf_zip",
            "{\"file_name\":\"agent-pkg.zip\",\"download_url\":\"" + url + "\"}");
        var e1 = new io.agentscope.core.event.ToolResultEndEvent("r-au", "c-1", "create_oaf_zip",
            io.agentscope.core.message.ToolResultState.SUCCESS);
        var s2 = new io.agentscope.core.event.ToolCallStartEvent("r-au", "c-2", "present_url");
        var d2 = new io.agentscope.core.event.ToolResultTextDeltaEvent("r-au", "c-2", "present_url",
            "{\"file_id\":\"fid-agui-1\",\"file_name\":\"agent-pkg.zip\",\"mime_type\":\"application/zip\",\"size\":1024}");
        var e2 = new io.agentscope.core.event.ToolResultEndEvent("r-au", "c-2", "present_url",
            io.agentscope.core.message.ToolResultState.SUCCESS);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just(s1, d1, e1, s2, d2, e2, new AgentEndEvent("r-au")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-au",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "pack")), null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        long fileReadyCount = frames.stream()
            .filter(f -> f.data() != null && f.data().contains("file_ready") && f.data().contains("fid-agui-1"))
            .count();
        assertEquals(1L, fileReadyCount);
        verify(assetStore).updateReplyId("fid-agui-1", "r-au");
        verify(assetStore).updateSessionId("fid-agui-1", threadId);
    }

    @Test
    void runsShouldAcceptStandardAguiFrontendToolsArrayWithoutError() throws Exception {
        var threadId = "t-agui-std-tools";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-std-tools");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-std-tools")));

        var json = "{\"threadId\":\"t-agui-std-tools\",\"runId\":\"r-std-tools\","
            + "\"messages\":[{\"id\":\"m1\",\"role\":\"user\",\"content\":\"hello\"}],"
            + "\"tools\":[{\"name\":\"sort_table\",\"description\":\"sort\",\"parameters\":{\"type\":\"object\"}}]}";
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var req = mapper.readValue(json, AguiRunController.AguiRunRequest.class);

        var frames = controller.runs(req, "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("RUN_FINISHED")));
        var captor = ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertTrue(!captor.getValue().messages().get(0).getMetadata()
            .containsKey(ToolFilterMiddleware.METADATA_TOOLS_KEY));
    }

    @Test
    void resolveToolsShouldPreferForwardedPropsAndFallbackOnlyForStringList() {
        assertEquals(List.of("echo"),
            AguiRunController.resolveTools(Map.of("tools", List.of("echo")), List.of("other")));
        assertEquals(List.of(),
            AguiRunController.resolveTools(Map.of("tools", List.of()), List.of("echo")));
        assertEquals(List.of("echo"),
            AguiRunController.resolveTools(null, List.of("echo")));
        assertEquals(null,
            AguiRunController.resolveTools(null, List.of()));
        assertEquals(null,
            AguiRunController.resolveTools(null, List.of(Map.of("name", "sort_table"))));
    }

    @Test
    void runsShouldIgnoreSystemPromptWhenFeatureDisabled() {
        var threadId = "t-sp-off";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-sp-off");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-sp-off")));

        controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-sp-off",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")),
                    null, Map.of("systemPrompt", "custom instruction"),
                    null, null, null, null, null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        var captor = ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertTrue(!captor.getValue().messages().get(0).getMetadata()
            .containsKey(io.agentmanager.framework.service.TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY));
    }

    @Test
    void runsShouldRejectTooLongSystemPromptWhenEnabled() {
        controller.setTurnSystemPromptEnabled(true);
        var tooLong = "x".repeat(
            io.agentmanager.framework.service.TurnSystemPromptMiddleware.MAX_SYSTEM_PROMPT_LENGTH + 1);

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest("t-sp-long", "r-sp-long",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")),
                    null, Map.of("systemPrompt", tooLong),
                    null, null, null, null, null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null && f.data().contains("system_prompt_too_long")));
        org.mockito.Mockito.verify(chatChannel, org.mockito.Mockito.never()).dispatchStream(any(InboundMessage.class));
    }

    @Test
    void runsShouldApplySystemPromptAndPropagateToHitlConfirmContext() {
        controller.setTurnSystemPromptEnabled(true);
        var threadId = "t-sp-hitl";
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-sp-hitl");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        var confirmEvent = new io.agentscope.core.event.RequireUserConfirmEvent(
            "r-sp-hitl",
            List.of(io.agentscope.core.message.ToolUseBlock.builder()
                .id("tc-sp-1").name("shell").input(Map.of("cmd", "ls")).build()));
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) confirmEvent, (AgentEvent) new AgentEndEvent("r-sp-hitl")));

        controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-sp-hitl",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")),
                    null, Map.of("systemPrompt", "forwarded prompt", "skills", List.of("ops")),
                    null, null, null, null, "top-level prompt"),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        var captor = ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertEquals("forwarded prompt", captor.getValue().messages().get(0).getMetadata()
            .get(io.agentmanager.framework.service.TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY));
        verify(runtimeService).storeConfirmContext(eq(threadId), eq(confirmEvent),
            eq(List.of("ops")), eq("forwarded prompt"));

        when(turnLeaseStore.acquire(eq(threadId), any())).thenReturn("tok-sp-resume");
        when(runtimeService.pendingTurnSkills(threadId)).thenReturn(List.of("ops"));
        when(runtimeService.pendingTurnSystemPrompt(threadId)).thenReturn("forwarded prompt");
        var confirmEvent2 = new io.agentscope.core.event.RequireUserConfirmEvent(
            "r-sp-resume",
            List.of(io.agentscope.core.message.ToolUseBlock.builder()
                .id("tc-sp-2").name("shell").input(Map.of("cmd", "pwd")).build()));
        when(runtimeService.resumeWithConfirmEvents(eq(threadId), org.mockito.ArgumentMatchers.isNull(), anyList(), any()))
            .thenReturn(Flux.just((AgentEvent) confirmEvent2, (AgentEvent) new AgentEndEvent("r-sp-resume")));

        controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-sp-resume", null,
                    List.of(new AguiRunController.AguiResumeDTO("r-sp-hitl:tc-sp-1", "resolved",
                        Map.of("approved", true)))),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        verify(runtimeService).storeConfirmContext(eq(threadId), eq(confirmEvent2),
            eq(List.of("ops")), eq("forwarded prompt"));
    }
    @Test
    void runsShouldInjectConnectorMetadataAndRegisterDynamicTools() {
        var threadId = "t-conn-1";
        var connectorService = mock(DynamicConnectorService.class);
        var specs = List.of(new ConnectorSpec("jira", "1.2.0"));
        var material = new ConnectorMaterial(
            new ConnectorDefinition("jira", "1.2.0", "sha", List.of()), Map.of());
        when(connectorService.resolve(specs)).thenReturn(List.of(material));
        ReflectionTestUtils.setField(controller, "dynamicConnectorService", connectorService);
        when(turnLeaseStore.tryAcquire(threadId)).thenReturn("tok-conn");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        lenient().when(agent.channel(any(ChatUiChannel.class))).thenReturn(chatChannel);
        when(chatChannel.dispatchStream(any(InboundMessage.class)))
            .thenReturn(Flux.just((AgentEvent) new AgentEndEvent("r-conn")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-conn",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")),
                    null,
                    Map.of("connectors", List.of(Map.of("connectorKey", "jira", "version", "1.2.0"))),
                    null, null, null, null, null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        var captor = ArgumentCaptor.forClass(InboundMessage.class);
        verify(chatChannel).dispatchStream(captor.capture());
        assertEquals(specs, captor.getValue().messages().get(0).getMetadata()
            .get(ConnectorToolFilterMiddleware.METADATA_CONNECTORS_KEY));
        verify(connectorService).resolve(specs);
        verify(connectorService).ensureRegistered(agent, List.of(material));
    }

    @Test
    void runsShouldRejectInvalidConnectorsWithSameValidationError() {
        var threadId = "t-conn-bad";
        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-bad",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")),
                    null,
                    Map.of("connectors", List.of(Map.of("connectorKey", "Bad Key", "version", "1.2.0"))),
                    null, null, null, null, null),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertTrue(frames.stream().anyMatch(f -> f.data() != null
            && f.data().contains("invalid_connectors: connectorKey 不合法")));
        org.mockito.Mockito.verify(chatChannel, org.mockito.Mockito.never()).dispatchStream(any(InboundMessage.class));
    }

    @Test
    void resumeShouldRegisterSnapshotConnectorsAndPropagateToReconfirm() {
        var threadId = "t-conn-resume";
        var connectorService = mock(DynamicConnectorService.class);
        var specs = List.of(new ConnectorSpec("jira", "1.2.0"));
        var material = new ConnectorMaterial(
            new ConnectorDefinition("jira", "1.2.0", "sha", List.of()), Map.of());
        when(connectorService.resolve(specs)).thenReturn(List.of(material));
        ReflectionTestUtils.setField(controller, "dynamicConnectorService", connectorService);
        when(turnLeaseStore.acquire(eq(threadId), any())).thenReturn("tok-conn-r");
        when(runtimeService.getAgent(threadId)).thenReturn(agent);
        when(runtimeService.pendingTurnConnectors(threadId)).thenReturn(specs);
        when(runtimeService.pendingTurnSkills(threadId)).thenReturn(List.of("ops"));
        when(runtimeService.pendingTurnSystemPrompt(threadId)).thenReturn("prompt");
        var confirmEvent = new io.agentscope.core.event.RequireUserConfirmEvent(
            "r-conn-resume",
            List.of(io.agentscope.core.message.ToolUseBlock.builder()
                .id("tc-2").name("mcp__jira__v1-2-0__search").input(Map.of("q", "x")).build()));
        when(runtimeService.resumeWithConfirmEvents(eq(threadId), org.mockito.ArgumentMatchers.isNull(), anyList(), any()))
            .thenReturn(Flux.just((AgentEvent) confirmEvent, (AgentEvent) new AgentEndEvent("r-conn-resume")));

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest(threadId, "r-conn-resume", null,
                    List.of(new AguiRunController.AguiResumeDTO("r-old:tc-1", "resolved",
                        Map.of("approved", true)))),
                "u-1", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(10));

        assertNotNull(frames);
        verify(connectorService).resolve(specs);
        verify(connectorService).ensureRegistered(agent, List.of(material));
        verify(runtimeService).storeConfirmContext(eq(threadId), eq(confirmEvent),
            eq(List.of("ops")), eq("prompt"), org.mockito.ArgumentMatchers.isNull(), eq(specs));
    }

}
