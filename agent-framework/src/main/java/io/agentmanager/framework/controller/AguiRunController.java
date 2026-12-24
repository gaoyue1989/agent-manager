package io.agentmanager.framework.controller;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.connector.ConnectorException;
import io.agentmanager.framework.connector.ConnectorMaterial;
import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentmanager.framework.connector.ConnectorSpecs;
import io.agentmanager.framework.connector.DynamicConnectorService;
import io.agentmanager.framework.service.ConnectorToolFilterMiddleware;
import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.ModelCatalog;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionEventTailer;
import io.agentmanager.framework.service.SessionTitleService;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.SkillFilterMiddleware;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.ToolFilterMiddleware;
import io.agentmanager.framework.service.TurnIntentStore;
import io.agentmanager.framework.service.TurnLeaseGuard;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentmanager.framework.service.TurnStopService;
import io.agentmanager.framework.service.TurnStopWatcher;
import io.agentmanager.framework.service.TurnToolSummaryTracker;
import io.agentmanager.framework.service.UiContextStore;
import io.agentmanager.framework.service.UploadWorkspaceInjector;
import io.agentmanager.framework.service.WorkspaceReader;
import io.agentmanager.framework.util.ExternalUrlSupport;
import io.agentmanager.framework.util.PathSafe;
import io.agentscope.core.agui.adapter.strategy.AguiStreamContext;
import io.agentscope.core.agui.encoder.AguiEventEncoder;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

@RestController
@RequestMapping("/agui")
@ConditionalOnProperty(name = "agent.agui.enabled", havingValue = "true", matchIfMissing = true)
public class AguiRunController {

    private static final Logger log = LoggerFactory.getLogger(AguiRunController.class);

    static Duration ACQUIRE_TIMEOUT = Duration.ofSeconds(120);
    static Duration ACQUIRE_WAIT = Duration.ofSeconds(15);
    static Duration TURN_INTENT_TTL = ACQUIRE_TIMEOUT.plusSeconds(60);
    static Duration TURN_INTENT_FAILED_TTL = Duration.ofMinutes(10);
    static Duration WAITING_FRAME_INTERVAL = Duration.ofSeconds(15);

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
        new com.fasterxml.jackson.databind.ObjectMapper();
    private static final AguiEventEncoder ENCODER = new AguiEventEncoder();

    private final AgentRuntimeService runtimeService;
    private final TurnLeaseStore turnLeaseStore;
    private final SessionEventBus eventBus;
    private final SessionEventTailer tailer;
    private final SessionUserStore sessionUserStore;
    private final SkillInjectionService skillInjectionService;
    private final McpToolRegistrar mcpToolRegistrar;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.config.StageProgressConfig stageProgressConfig;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.service.TurnStopWatcher turnStopWatcher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.config.TurnStopSettings turnStopSettings;
    private final AguiEventCodec codec;
    private final AgentManagerProperties props;
    private final Duration heartbeatInterval;

    @Autowired(required = false)
    private io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager sandboxLifecycle;

    @Autowired(required = false)
    private io.agentmanager.framework.service.SessionMessageStore sessionMessageStore;

    @Autowired(required = false)
    private io.agentmanager.framework.config.HistoryConfig historyConfig;

    @Autowired(required = false)
    private UploadWorkspaceInjector workspaceInjector;

    @Autowired(required = false)
    private SandboxRuntime sandboxRuntime;

    @Autowired(required = false)
    private ModelCatalog modelCatalog;

    @Autowired(required = false)
    private SessionTitleService sessionTitleService;

    @Autowired(required = false)
    private FileAssetStore fileAssetStore;

    @Autowired(required = false)
    private WorkspaceReader workspaceReader;

    @Autowired(required = false)
    private TurnIntentStore turnIntentStore;

    @Autowired(required = false)
    private TurnStopService turnStopService;

    @Autowired(required = false)
    private io.agentmanager.framework.service.RemoteConfirmBridge remoteConfirmBridge;

    @Autowired(required = false)
    private DynamicConnectorService dynamicConnectorService;

    private final java.util.concurrent.ConcurrentHashMap<String, String> toolCallNames =
        new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.concurrent.ConcurrentHashMap<String, StringBuilder> presentFileBuffers =
        new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.concurrent.ConcurrentHashMap<String, StringBuilder> writeFileInputBuffers =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static final int PRESENT_FILE_BUFFER_MAX = 64 * 1024;
    private volatile io.agentmanager.framework.service.FileDeliveryService cachedFileDelivery;

    @Autowired(required = false)
    private io.agentmanager.framework.service.SandboxOutputAutoPresenter sandboxOutputAutoPresenter;

    @org.springframework.beans.factory.annotation.Value("${agent.turn.system-prompt-enabled:${AGENT_TURN_SYSTEM_PROMPT_ENABLED:false}}")
    private boolean turnSystemPromptEnabled = false;

    void setTurnSystemPromptEnabled(boolean turnSystemPromptEnabled) {
        this.turnSystemPromptEnabled = turnSystemPromptEnabled;
    }

    public AguiRunController(AgentRuntimeService runtimeService,
                             TurnLeaseStore turnLeaseStore,
                             SessionEventBus eventBus,
                             SessionEventTailer tailer,
                             SessionUserStore sessionUserStore,
                             SkillInjectionService skillInjectionService,
                             McpToolRegistrar mcpToolRegistrar,
                             AguiEventCodec codec,
                             AgentManagerProperties managerProps) {
        this.runtimeService = runtimeService;
        this.turnLeaseStore = turnLeaseStore;
        this.eventBus = eventBus;
        this.tailer = tailer;
        this.sessionUserStore = sessionUserStore;
        this.skillInjectionService = skillInjectionService;
        this.mcpToolRegistrar = mcpToolRegistrar;
        this.codec = codec;
        this.props = managerProps;
        this.heartbeatInterval = Duration.ofSeconds(managerProps.sse().heartbeatSeconds());
    }

    public record AguiRunRequest(String threadId, String runId, List<AguiMessageDTO> messages,
                                 List<AguiResumeDTO> resume, Map<String, Object> forwardedProps,
                                 List<String> fileIds, String model, List<String> skills,
                                 List<Object> tools, String systemPrompt,
                                 List<ConnectorSpec> connectors) {
        public AguiRunRequest(String threadId, String runId, List<AguiMessageDTO> messages,
                              List<AguiResumeDTO> resume) {
            this(threadId, runId, messages, resume, null, null, null, null, null, null, null);
        }

        public AguiRunRequest(String threadId, String runId, List<AguiMessageDTO> messages,
                              List<AguiResumeDTO> resume, Map<String, Object> forwardedProps,
                              List<String> fileIds, String model, List<String> skills,
                              List<Object> tools) {
            this(threadId, runId, messages, resume, forwardedProps, fileIds, model, skills, tools, null, null);
        }

        public AguiRunRequest(String threadId, String runId, List<AguiMessageDTO> messages,
                              List<AguiResumeDTO> resume, Map<String, Object> forwardedProps,
                              List<String> fileIds, String model, List<String> skills,
                              List<Object> tools, String systemPrompt) {
            this(threadId, runId, messages, resume, forwardedProps, fileIds, model, skills, tools, systemPrompt, null);
        }
    }

    public record AguiMessageDTO(String id, String role, Object content) {
    }

    public record AguiResumeDTO(String interruptId, String status, Map<String, Object> payload) {
    }

    public Flux<ServerSentEvent<String>> runs(AguiRunRequest body,
                                              String headerUserId,
                                              HttpHeaders requestHeaders) {
        return runs(body, headerUserId, null, requestHeaders);
    }

    @PostMapping("/runs")
    public Flux<ServerSentEvent<String>> runs(@RequestBody AguiRunRequest body,
                                              @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
                                              @RequestHeader(value = "X-Forwarded-Prefix", required = false) String forwardedPrefixHeader,
                                              @RequestHeader(required = false) HttpHeaders requestHeaders) {
        boolean isNewSession = body.threadId() == null || body.threadId().isBlank();
        var threadId = PathSafe.sanitize(isNewSession
            ? UUID.randomUUID().toString() : body.threadId());
        var runId = PathSafe.sanitize(body.runId() == null || body.runId().isBlank()
            ? UUID.randomUUID().toString() : body.runId());
        var userId = io.agentmanager.framework.service.SessionAccessGuard.normalizeRequester(headerUserId);
        var forwardedPrefix = ExternalUrlSupport.normalizePrefix(forwardedPrefixHeader);

        log.info("[agui] run start: threadId={}, runId={}, userId={}, hasResume={}",
            threadId, runId, userId, body.resume() != null && !body.resume().isEmpty());

        if (!isNewSession && !io.agentmanager.framework.service.SessionAccessGuard.ownedBy(
                sessionUserStore, threadId, userId)) {
            log.info("[agui] reject foreign session: threadId={}, userId={}", threadId, userId);
            return Flux.just(runErrorSSE(threadId, runId,
                "thread_not_found: session '" + threadId + "' not found"));
        }

        if (!isNewSession && SessionUserStore.PROTOCOL_NATIVE.equals(
                sessionUserStore.findProtocolBySession(threadId))) {
            log.info("[agui] reject native session on agui endpoint: threadId={}", threadId);
            throw new ProtocolMismatchException(threadId, SessionUserStore.PROTOCOL_NATIVE);
        }

        var forwardHeaders = io.agentmanager.framework.mcp.ChatRequestHeaders.capture(
            requestHeaders, mcpToolRegistrar != null ? mcpToolRegistrar.getForwardHeaderNames() : null);

        if (body.resume() != null && !body.resume().isEmpty()) {
            return resumeRun(threadId, runId, userId, body.resume(), forwardedPrefix, forwardHeaders, requestHeaders);
        }

        List<String> fileIds = resolveStringList(body.forwardedProps(), "fileIds", body.fileIds());
        String model = resolveString(body.forwardedProps(), "model", body.model());
        List<String> skills = resolveStringList(body.forwardedProps(), "skills", body.skills());
        List<String> tools = resolveTools(body.forwardedProps(), body.tools());
        String rawSystemPrompt = resolveString(body.forwardedProps(), "systemPrompt", body.systemPrompt());
        final List<ConnectorSpec> connectors;
        try {
            connectors = resolveConnectors(body.forwardedProps(), body.connectors());
        } catch (ConnectorException e) {
            return Flux.just(runErrorSSE(threadId, runId, e.errorMessage()));
        }

        String text = extractLatestUserText(body.messages());
        if ((text == null || text.isBlank()) && (fileIds == null || fileIds.isEmpty())) {
            return Flux.just(runErrorSSE(threadId, runId, "invalid_input_error: no user message"));
        }

        final String effectiveSystemPrompt;
        if (rawSystemPrompt != null && !rawSystemPrompt.isBlank()) {
            if (!turnSystemPromptEnabled) {
                log.warn("[agui] ignoring systemPrompt because AGENT_TURN_SYSTEM_PROMPT_ENABLED=false (sid={})", threadId);
                effectiveSystemPrompt = null;
            } else if (rawSystemPrompt.length() > io.agentmanager.framework.service.TurnSystemPromptMiddleware.MAX_SYSTEM_PROMPT_LENGTH) {
                return Flux.just(runErrorSSE(threadId, runId,
                    "system_prompt_too_long: systemPrompt exceeds max length "
                        + io.agentmanager.framework.service.TurnSystemPromptMiddleware.MAX_SYSTEM_PROMPT_LENGTH));
            } else {
                effectiveSystemPrompt = rawSystemPrompt;
            }
        } else {
            effectiveSystemPrompt = null;
        }

        boolean modelProvided = model != null;
        String requestedModel = modelProvided ? model.trim() : "";
        if (modelProvided && !ModelCatalog.isSystemSelection(requestedModel)) {
            var reject = modelCatalog != null ? modelCatalog.validateSelectable(requestedModel) : null;
            if (reject != null) {
                log.info("[agui] reject model selection: threadId={}, model={}, reason={}",
                    threadId, requestedModel, reject);
                return Flux.just(runErrorSSE(threadId, runId, reject + ": " + requestedModel));
            }
        }

        if (connectors != null && !connectors.isEmpty()) {
            try {
                var materials = resolveConnectorMaterials(connectors);
                registerConnectors(threadId, materials);
            } catch (ConnectorException e) {
                return Flux.just(runErrorSSE(threadId, runId, e.errorMessage()));
            }
        }

        if (sandboxLifecycle != null) {
            var quotaReject = sandboxLifecycle.precheck(userId, threadId);
            if (quotaReject != null) {
                log.info("[agui] quota exhausted precheck reject: threadId={}, user={}, bindings={}",
                    threadId, userId, quotaReject.bindings().size());
                return Flux.just(runErrorSSE(threadId, runId, quotaReject.sseFrameJson()));
            }
        }

        sessionUserStore.upsert(threadId, userId, SessionUserStore.PROTOCOL_AGUI);

        if (modelProvided) {
            sessionUserStore.upsertModel(threadId,
                ModelCatalog.isSystemSelection(requestedModel) ? "" : requestedModel);
        }

        if (sessionTitleService != null && text != null && !text.isBlank()) {
            sessionTitleService.generateAsync(threadId, text, userId);
        }

        return newRun(threadId, runId, userId, text == null ? "" : text,
            fileIds, skills, tools, connectors, effectiveSystemPrompt, forwardedPrefix, forwardHeaders);
    }

    static String extractLatestUserText(List<AguiMessageDTO> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            var m = messages.get(i);
            if (m == null || !"user".equalsIgnoreCase(m.role())) {
                continue;
            }
            var c = m.content();
            if (c instanceof String s) {
                return s;
            }
            if (c instanceof List<?> blocks) {
                var sb = new StringBuilder();
                for (var b : blocks) {
                    if (b instanceof Map<?, ?> bm && "text".equals(String.valueOf(bm.get("type")))) {
                        sb.append(String.valueOf(bm.get("text")));
                    }
                }
                return sb.toString();
            }
            return c == null ? null : String.valueOf(c);
        }
        return null;
    }

    private static String resolveString(Map<String, Object> forwardedProps, String key, String fallback) {
        if (forwardedProps != null && forwardedProps.containsKey(key)) {
            var val = forwardedProps.get(key);
            return val == null ? null : String.valueOf(val);
        }
        return fallback;
    }

    private static List<String> resolveStringList(Map<String, Object> forwardedProps, String key,
                                                  List<String> fallback) {
        if (forwardedProps != null && forwardedProps.containsKey(key)) {
            var val = forwardedProps.get(key);
            if (val == null) {
                return null;
            }
            if (val instanceof List<?> raw) {
                var list = new ArrayList<String>(raw.size());
                for (var item : raw) {
                    if (item != null) {
                        list.add(String.valueOf(item));
                    }
                }
                return list;
            }
        }
        return fallback;
    }

    static List<String> resolveTools(Map<String, Object> forwardedProps, List<Object> fallbackTools) {
        if (forwardedProps != null && forwardedProps.containsKey("tools")) {
            return resolveStringList(forwardedProps, "tools", null);
        }
        if (fallbackTools == null || fallbackTools.isEmpty()) {
            return null;
        }
        var list = new ArrayList<String>(fallbackTools.size());
        for (var item : fallbackTools) {
            if (!(item instanceof String s)) {
                return null;
            }
            list.add(s);
        }
        return list;
    }

    static List<ConnectorSpec> resolveConnectors(Map<String, Object> forwardedProps,
                                                List<ConnectorSpec> fallback) {
        if (forwardedProps != null && forwardedProps.containsKey("connectors")) {
            return ConnectorSpecs.fromRaw(forwardedProps.get("connectors"));
        }
        return ConnectorSpecs.validate(fallback);
    }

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
            HttpHeaders requestHeaders,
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

    private Flux<ServerSentEvent<String>> newRun(String threadId, String runId, String userId,
                                                 String text, List<String> fileIds,
                                                 List<String> skills, List<String> tools,
                                                 List<ConnectorSpec> connectors,
                                                 String effectiveSystemPrompt,
                                                 String forwardedPrefix,
                                                 io.agentmanager.framework.mcp.ChatRequestHeaders forwardHeaders) {
        return Flux.<ServerSentEvent<String>>create(sink -> {
            if (turnIntentStore != null) {
                turnIntentStore.register(threadId, runId, TURN_INTENT_TTL);
            }
            if (turnStopWatcher != null
                    && (turnStopSettings == null || turnStopSettings.enabled())) {
                turnStopWatcher.registerQueued(threadId, runId);
            }
            var token = turnLeaseStore.tryAcquire(threadId);

            long deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT.toMillis();
            long nextCommentAt = System.currentTimeMillis();
            while (token == null && System.currentTimeMillis() < deadline) {
                long now = System.currentTimeMillis();
                if (now >= nextCommentAt) {
                    sink.next(commentFrame());
                    nextCommentAt = now + WAITING_FRAME_INTERVAL.toMillis();
                }
                boolean queuedStop = turnStopWatcher != null
                    ? turnStopWatcher.isStopRequested(runId)
                    : (turnStopService != null && turnStopService.matches(threadId, runId));
                if (queuedStop) {
                    if (turnStopWatcher != null) {
                        turnStopWatcher.unregister(threadId, runId);
                    } else {
                        turnStopService.clear(threadId, runId);
                    }
                    clearTurnIntent(threadId, runId);
                    log.info("[agui] queued run cancelled by user (sid={}, rid={})", threadId, runId);
                    sink.next(runStartedSSE(threadId, runId));
                    sink.next(cancelledControlSSE(threadId, runId, "user_stopped"));
                    sink.next(runFinishedSSE(threadId, runId));
                    sink.complete();
                    return;
                }
                try {
                    Thread.sleep(stopPollIntervalMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (turnStopWatcher != null) {
                        turnStopWatcher.unregister(threadId, runId);
                    }
                    clearTurnIntent(threadId, runId);
                    sink.complete();
                    return;
                }
                token = turnLeaseStore.tryAcquire(threadId);
            }
            if (token == null) {
                String err = "turn_in_progress: session '" + threadId + "' has an active turn";
                failTurnIntent(threadId, runId, err);
                if (turnStopWatcher != null) {
                    turnStopWatcher.unregister(threadId, runId);
                }
                sink.next(runErrorSSE(threadId, runId, err));
                sink.complete();
                return;
            }

            if (turnStopWatcher != null && turnStopWatcher.unregisterRegistrationOnly(runId)) {
                turnStopWatcher.unregister(threadId, runId);
                turnLeaseStore.release(threadId, token);
                clearTurnIntent(threadId, runId);
                log.info("[agui] queued run cancelled at lease handoff (sid={}, rid={})", threadId, runId);
                sink.next(runStartedSSE(threadId, runId));
                sink.next(cancelledControlSSE(threadId, runId, "user_stopped"));
                sink.next(runFinishedSSE(threadId, runId));
                sink.complete();
                return;
            }

            if (runtimeService.hasPendingConfirm(threadId)) {
                turnLeaseStore.release(threadId, token);
                clearTurnIntent(threadId, runId);
                sink.next(runErrorSSE(threadId, runId,
                    "turn_pending_confirm: session '" + threadId
                        + "' is in ASKING state; send resume[] to resolve the pending interrupts"));
                sink.complete();
                return;
            }

            TurnLeaseGuard lease;
            try {
                lease = new TurnLeaseGuard(turnLeaseStore, threadId, token);
            } catch (Exception e) {
                log.error("[agui] failed to start lease renewer, releasing lease (sid={}): {}",
                    threadId, e.getMessage());
                turnLeaseStore.release(threadId, token);
                var err = "turn_setup_failed: " + (e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName());
                failTurnIntent(threadId, runId, err);
                sink.next(runErrorSSE(threadId, runId, err));
                sink.complete();
                return;
            }

            if (turnStopWatcher != null
                    && (turnStopSettings == null || turnStopSettings.enabled())) {
                turnStopWatcher.register(threadId, runId);
            }

            if (sandboxLifecycle != null) {
                sandboxLifecycle.onTurnStart(threadId);
            }

            long turnStartMs = System.currentTimeMillis();
            var turnStartedAt = new java.util.concurrent.atomic.AtomicLong(turnStartMs);
            var sandboxRebuildNotified = new AtomicBoolean(false);
            var turnEnded = new AtomicBoolean(false);
            var toolSummary = new TurnToolSummaryTracker(threadId, runId,
                (type, payload) -> emitSyntheticAgui(threadId, runId, type, payload),
                mcpToolRegistrar::displayNameFor);
            var directReturnSignal = new io.agentmanager.framework.service.DirectReturnSignalTracker(
                mcpToolRegistrar::resolveToolCallMeta,
                (type, payload) -> emitSyntheticAgui(threadId, runId, type, payload));
            var directReturnJoiner = new io.agentmanager.framework.service.DirectReturnDeltaJoiner();
            var codecCtx = codec.newContext(threadId, runId);
            var stageProgress = (stageProgressConfig == null || stageProgressConfig.enabled())
                ? new io.agentmanager.framework.service.StageProgressTracker(
                    threadId, runId,
                    (type, payload) -> emitSyntheticAgui(threadId, runId, type, payload),
                    mcpToolRegistrar::displayNameFor,
                    delta -> {
                        String pa = codec.encode(delta, codecCtx);
                        if (pa != null && !pa.isEmpty()) {
                            eventBus.emitRaw(threadId, runId, delta.getType().name(), pa);
                        }
                    })
                : null;
            var renderer = new AguiTailRenderer(threadId, runId);
            var turnBucketKeys = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
            lease.setOnForceRelease(() -> {
                if (lease.tryMarkLostNotified()) {
                    sink.next(runErrorSSE(threadId, runId,
                        "turn_lease_max_lifetime_exceeded: turn exceeded maximum lease lifetime"));
                }
                endTurnAndCleanup(lease, threadId, runId, turnEnded, turnBucketKeys);
            });
            var emittedFileIds = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
            var busSub = new java.util.concurrent.atomic.AtomicReference<reactor.core.Disposable>();

            try {
                eventBus.beginTurn(threadId);

                var processedMessage = skills != null
                    ? skillInjectionService.injectSkillReferences(text, userId, skills)
                    : skillInjectionService.injectSkillReferences(text, userId);

                List<String> injectableFileIds = null;
                boolean sandboxOn = sandboxRuntime != null && sandboxRuntime.enabled();
                if (fileIds != null && !fileIds.isEmpty() && workspaceInjector != null) {
                    injectableFileIds = workspaceInjector.assignWorkspacePaths(fileIds, userId, threadId);
                    if (!sandboxOn) {
                        for (var fileId : injectableFileIds) {
                            workspaceInjector.injectToWorkspace(fileId, threadId);
                        }
                    }
                }

                var msgMeta = new java.util.HashMap<String, Object>();
                msgMeta.put(UiContextStore.METADATA_SESSION_KEY, threadId);
                msgMeta.put(io.agentmanager.framework.service.StateDataParser.METADATA_TURN_REPLY_ID, runId);
                if (skills != null) {
                    msgMeta.put(SkillFilterMiddleware.METADATA_SKILLS_KEY, skills);
                }
                if (tools != null) {
                    msgMeta.put(ToolFilterMiddleware.METADATA_TOOLS_KEY, tools);
                }
                if (connectors != null) {
                    msgMeta.put(ConnectorToolFilterMiddleware.METADATA_CONNECTORS_KEY, connectors);
                }
                if (effectiveSystemPrompt != null) {
                    msgMeta.put(io.agentmanager.framework.service.TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY,
                        effectiveSystemPrompt);
                }
                if (injectableFileIds != null && !injectableFileIds.isEmpty()) {
                    msgMeta.put(UploadWorkspaceInjector.METADATA_FILE_IDS, injectableFileIds);
                }
                if (stageProgress != null) {
                    msgMeta.put(io.agentmanager.framework.service.StageProgressMiddleware.METADATA_STAGE_PROGRESS_KEY, Boolean.TRUE);
                }

                var msgBuilder = Msg.builder().role(MsgRole.USER).name(userId).metadata(msgMeta);
                if (workspaceInjector != null && injectableFileIds != null && !injectableFileIds.isEmpty()) {
                    msgBuilder.content(workspaceInjector.buildContentBlocks(injectableFileIds, processedMessage, userId));
                } else {
                    msgBuilder.textContent(processedMessage);
                }
                var msg = msgBuilder.build();

                if (sessionMessageStore != null
                        && (historyConfig == null || historyConfig.archiveEnabled())) {
                    io.agentmanager.framework.service.SessionMessageArchiveStateStore
                        .archiveUserInput(sessionMessageStore,
                            runtimeService.channelSlotKey(threadId), List.of(msg));
                }

                var sub = eventBus.subscribeEnveloped(threadId, 0, runId);
                busSub.set(sub.events()
                    .flatMapIterable(e -> renderer.render(e, threadId))
                    .mergeWith(heartbeatFlux().takeUntilOther(sub.completion()))
                    .subscribe(
                        sink::next,
                        e -> {
                            log.warn("[agui] event bus subscription error (sid={}): {}",
                                threadId, e.getMessage());
                            sink.error(e);
                        },
                        sink::complete));

                var agent = runtimeService.getAgent(threadId);
                if (agent == null) {
                    throw new IllegalStateException("no active agent");
                }
                var channel = agent.channel(ChatUiChannel.perPeer());
                var inbound = InboundMessage.dm(channel.channelId(), threadId, List.of(msg))
                    .withRuntimeContext(forwardHeaders.toRuntimeContext());
                channel.dispatchStream(inbound)
                    .subscribe(
                        event -> handleEventAndEmit(event, threadId, runId, userId, lease, sink,
                            turnEnded, turnStartedAt, sandboxRebuildNotified, toolSummary, codecCtx,
                            turnBucketKeys, emittedFileIds, skills, effectiveSystemPrompt, connectors, forwardedPrefix, directReturnSignal, directReturnJoiner, stageProgress),
                        e -> {
                            log.warn("[agui] run stream error (sid={}): {}", threadId, e.getMessage());
                            emitStreamError(threadId, runId, lease, e);
                            endTurnAndCleanup(lease, threadId, runId, turnEnded, turnBucketKeys);
                        },
                        () -> endTurnAndCleanup(lease, threadId, runId, turnEnded, turnBucketKeys));
            } catch (Exception e) {
                log.warn("[agui] run setup failed, rolling back (sid={}): {}", threadId, e.getMessage());
                var err = "turn_setup_failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                failTurnIntent(threadId, runId, err);
                if (turnStopWatcher != null) {
                    turnStopWatcher.unregister(threadId, runId);
                }
                if (sandboxLifecycle != null) {
                    sandboxLifecycle.onTurnEnd(threadId);
                }
                TurnFinalizer.abortSetup(eventBus, lease, sink, threadId,
                    runErrorSSE(threadId, runId, err));
                return;
            }

            sink.onCancel(() -> {
                log.info("[agui] SSE disconnected, run continues (sid={}, rid={})", threadId, runId);
                var activeBusSub = busSub.getAndSet(null);
                if (activeBusSub != null) {
                    activeBusSub.dispose();
                }
            });
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    private Flux<ServerSentEvent<String>> resumeRun(String threadId, String runId, String userId,
                                                    List<AguiResumeDTO> resumes,
                                                    String forwardedPrefix,
                                                    io.agentmanager.framework.mcp.ChatRequestHeaders forwardHeaders,
                                                    HttpHeaders requestHeaders) {
        return Flux.<ServerSentEvent<String>>create(sink -> {
            List<Map<String, Object>> results;
            try {
                results = translateResumes(resumes);
            } catch (IllegalArgumentException e) {
                sink.next(runErrorSSE(threadId, runId, "invalid_resume: " + e.getMessage()));
                sink.complete();
                return;
            }

            String remoteConfirmKey = extractRemoteConfirmKey(resumes);
            if (remoteConfirmKey != null) {
                if (remoteConfirmBridge == null) {
                    sink.next(runErrorSSE(threadId, runId, "remote_confirm_bridge_unavailable"));
                    sink.complete();
                    return;
                }
                try {
                    var routed = remoteConfirmBridge.routeDecision(threadId, remoteConfirmKey, results);
                    sink.next(runStartedSSE(threadId, runId));
                    sink.next(customControlSSE(threadId, runId, "confirm_routed", routed));
                    sink.next(runFinishedSSE(threadId, runId));
                } catch (Exception e) {
                    log.warn("[agui] remote confirm route failed (sid={}): {}", threadId, e.getMessage());
                    sink.next(runErrorSSE(threadId, runId, e.getMessage() != null
                        ? e.getMessage() : e.getClass().getSimpleName()));
                }
                sink.complete();
                return;
            }

            try {
                runtimeService.checkConfirmAvailable(threadId);
            } catch (Exception e) {
                sink.next(runErrorSSE(threadId, runId, e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName()));
                sink.complete();
                return;
            }

            final java.util.List<ConnectorSpec> turnConnectors;
            final io.agentmanager.framework.mcp.ChatRequestHeaders effectiveForwardHeaders;
            try {
                turnConnectors = runtimeService.pendingTurnConnectors(threadId);
                List<ConnectorMaterial> turnMaterials = List.of();
                if (turnConnectors != null && !turnConnectors.isEmpty()) {
                    turnMaterials = resolveConnectorMaterials(turnConnectors);
                    registerConnectors(threadId, turnMaterials);
                }
                effectiveForwardHeaders = mergeForwardHeaders(forwardHeaders, requestHeaders, turnMaterials);
            } catch (ConnectorException e) {
                sink.next(runErrorSSE(threadId, runId, e.errorMessage()));
                sink.complete();
                return;
            }

            var token = turnLeaseStore.acquire(threadId, ACQUIRE_WAIT);
            if (token == null) {
                sink.next(runErrorSSE(threadId, runId,
                    "turn_in_progress: session '" + threadId + "' has an active turn"));
                sink.complete();
                return;
            }
            TurnLeaseGuard lease;
            try {
                lease = new TurnLeaseGuard(turnLeaseStore, threadId, token);
            } catch (Exception e) {
                log.error("[agui] failed to start resume lease renewer, releasing lease (sid={}): {}",
                    threadId, e.getMessage());
                turnLeaseStore.release(threadId, token);
                sink.next(runErrorSSE(threadId, runId, "turn_setup_failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
                sink.complete();
                return;
            }

            if (turnStopWatcher != null
                    && (turnStopSettings == null || turnStopSettings.enabled())) {
                turnStopWatcher.register(threadId, runId);
            }

            if (sandboxLifecycle != null) {
                sandboxLifecycle.onTurnStart(threadId);
            }

            long turnStartMs = System.currentTimeMillis();
            var turnStartedAt = new java.util.concurrent.atomic.AtomicLong(turnStartMs);
            var sandboxRebuildNotified = new AtomicBoolean(false);
            var turnEnded = new AtomicBoolean(false);
            var toolSummary = new TurnToolSummaryTracker(threadId, runId,
                (type, payload) -> emitSyntheticAgui(threadId, runId, type, payload),
                mcpToolRegistrar::displayNameFor);
            var directReturnSignal = new io.agentmanager.framework.service.DirectReturnSignalTracker(
                mcpToolRegistrar::resolveToolCallMeta,
                (type, payload) -> emitSyntheticAgui(threadId, runId, type, payload));
            var directReturnJoiner = new io.agentmanager.framework.service.DirectReturnDeltaJoiner();
            var codecCtx = codec.newContext(threadId, runId);
            var stageProgress = (stageProgressConfig == null || stageProgressConfig.enabled())
                ? new io.agentmanager.framework.service.StageProgressTracker(
                    threadId, runId,
                    (type, payload) -> emitSyntheticAgui(threadId, runId, type, payload),
                    mcpToolRegistrar::displayNameFor,
                    delta -> {
                        String pa = codec.encode(delta, codecCtx);
                        if (pa != null && !pa.isEmpty()) {
                            eventBus.emitRaw(threadId, runId, delta.getType().name(), pa);
                        }
                    })
                : null;
            var renderer = new AguiTailRenderer(threadId, runId);
            var turnBucketKeys = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
            lease.setOnForceRelease(() -> {
                if (lease.tryMarkLostNotified()) {
                    sink.next(runErrorSSE(threadId, runId,
                        "turn_lease_max_lifetime_exceeded: turn exceeded maximum lease lifetime"));
                }
                endTurnAndCleanup(lease, threadId, runId, turnEnded, turnBucketKeys);
            });
            var emittedFileIds = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();

            java.util.List<String> turnSkills;
            String turnSystemPrompt;
            Flux<AgentEvent> resumeFlux;
            try {
                var pending = runtimeService.findPendingConfirm(threadId);
                if (pending != null) {
                    @SuppressWarnings("unchecked")
                    var tools = (List<Map<String, Object>>) pending.get("tools");
                    if (tools != null) {
                        for (var tc : tools) {
                            var tcId = String.valueOf(tc.get("tool_call_id"));
                            boolean confirmedThisRun = results.stream()
                                .anyMatch(r -> tcId.equals(String.valueOf(r.get("tool_call_id"))));
                            if (confirmedThisRun) {
                                codecCtx.startToolCall(tcId, String.valueOf(tc.get("name")));
                                codecCtx.drainEvents();
                            }
                        }
                    }
                }
                turnSkills = runtimeService.pendingTurnSkills(threadId);
                turnSystemPrompt = runtimeService.pendingTurnSystemPrompt(threadId);
                eventBus.beginTurn(threadId);
                resumeFlux = runtimeService.resumeWithConfirmEvents(threadId, null, results, effectiveForwardHeaders);
            } catch (Exception e) {
                log.warn("[agui] resume setup failed, rolling back (sid={}): {}", threadId, e.getMessage());
                if (turnStopWatcher != null) {
                    turnStopWatcher.unregister(threadId, runId);
                }
                if (sandboxLifecycle != null) {
                    sandboxLifecycle.onTurnEnd(threadId);
                }
                TurnFinalizer.abortSetup(eventBus, lease, sink, threadId,
                    runErrorSSE(threadId, runId, e.getMessage() != null
                        ? e.getMessage() : e.getClass().getSimpleName()));
                return;
            }

            var sub = eventBus.subscribeEnveloped(threadId, 0, runId);
            var resumeBusSub = sub.events()
                .flatMapIterable(e -> renderer.render(e, threadId))
                .mergeWith(heartbeatFlux().takeUntilOther(sub.completion()))
                .subscribe(
                    sink::next,
                    e -> {
                        log.warn("[agui] event bus subscription error on resume (sid={}): {}",
                            threadId, e.getMessage());
                        sink.error(e);
                    },
                    sink::complete);

            resumeFlux.subscribe(
                event -> handleEventAndEmit(event, threadId, runId, userId, lease, sink,
                    turnEnded, turnStartedAt, sandboxRebuildNotified, toolSummary, codecCtx,
                    turnBucketKeys, emittedFileIds, turnSkills, turnSystemPrompt, turnConnectors, forwardedPrefix, directReturnSignal, directReturnJoiner, stageProgress),
                e -> {
                    log.warn("[agui] resume stream error (sid={}): {}", threadId, e.getMessage());
                    emitStreamError(threadId, runId, lease, e);
                    endTurnAndCleanup(lease, threadId, runId, turnEnded, turnBucketKeys);
                },
                () -> endTurnAndCleanup(lease, threadId, runId, turnEnded, turnBucketKeys));

            sink.onCancel(() -> {
                log.info("[agui] SSE disconnected on resume, agent continues (sid={}, rid={})",
                    threadId, runId);
                resumeBusSub.dispose();
            });
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    static List<Map<String, Object>> translateResumes(List<AguiResumeDTO> resumes) {
        var results = new ArrayList<Map<String, Object>>();
        for (var r : resumes) {
            if (r == null || r.interruptId() == null || r.interruptId().isBlank()) {
                throw new IllegalArgumentException("resume.interruptId is required");
            }
            var interruptId = r.interruptId();
            int sep = interruptId.lastIndexOf(':');
            if (sep <= 0 || sep == interruptId.length() - 1) {
                throw new IllegalArgumentException(
                    "resume.interruptId must be '<runId>:<toolCallId>': " + interruptId);
            }
            var toolCallId = interruptId.substring(sep + 1);
            boolean approved = false;
            if ("resolved".equalsIgnoreCase(r.status()) && r.payload() != null) {
                approved = Boolean.TRUE.equals(r.payload().get("approved"));
            }
            boolean acceptRule = r.payload() != null
                && Boolean.TRUE.equals(r.payload().get("acceptRule"));
            var row = new LinkedHashMap<String, Object>();
            row.put("tool_call_id", toolCallId);
            row.put("confirmed", approved);
            row.put("accept_rule", acceptRule);
            results.add(row);
        }
        return results;
    }

    @GetMapping("/threads/{threadId}/events")
    public Flux<ServerSentEvent<String>> events(
            @PathVariable String threadId,
            @RequestParam(value = "afterSeq", defaultValue = "0") int afterSeq,
            @RequestParam(value = "runId", required = false) String runId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        var sid = PathSafe.sanitize(threadId);
        if (!io.agentmanager.framework.service.SessionAccessGuard.ownedBy(
                sessionUserStore, sid, headerUserId)) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Session '" + sid + "' not found");
        }
        if (SessionUserStore.PROTOCOL_NATIVE.equals(sessionUserStore.findProtocolBySession(sid))) {
            throw new ProtocolMismatchException(sid, SessionUserStore.PROTOCOL_NATIVE);
        }
        var rid = runId == null || runId.isBlank() ? null : PathSafe.sanitize(runId);
        var renderer = new AguiTailRenderer(sid, rid == null ? "" : rid);
        return tailer.tail(sid, rid, afterSeq, renderer);
    }

    private void handleEventAndEmit(AgentEvent event, String sessionId, String replyId,
                                    String userId, TurnLeaseGuard lease,
                                    FluxSink<ServerSentEvent<String>> sink,
                                    AtomicBoolean turnEnded,
                                    java.util.concurrent.atomic.AtomicLong turnStartedAt,
                                    AtomicBoolean sandboxRebuildNotified,
                                    TurnToolSummaryTracker toolSummary,
                                    AguiStreamContext codecCtx,
                                    java.util.Set<String> turnBucketKeys,
                                    java.util.Set<String> emittedFileIds,
                                    java.util.List<String> turnSkills,
                                    String turnSystemPrompt,
                                    java.util.List<ConnectorSpec> turnConnectors,
                                    String forwardedPrefix,
                                    io.agentmanager.framework.service.DirectReturnSignalTracker directReturnSignal,
                                    io.agentmanager.framework.service.DirectReturnDeltaJoiner directReturnJoiner,
                                    io.agentmanager.framework.service.StageProgressTracker stageProgress) {
        if (stopIfLeaseLost(lease, sessionId, replyId, sink)) {
            if (turnStopWatcher != null) {
                turnStopWatcher.unregister(sessionId, replyId);
            }
            return;
        }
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
        directReturnSignal.onEvent(event);

        if (!(event instanceof io.agentscope.core.event.AgentStartEvent)
                && !sandboxRebuildNotified.get() && sandboxLifecycle != null
                && sandboxLifecycle.popSandboxRebuiltSince(sessionId, turnStartedAt.get())) {
            sandboxRebuildNotified.set(true);
            emitSyntheticAgui(sessionId, replyId, "sandbox_rebuilt",
                "{\"type\":\"sandbox_rebuilt\",\"message\":\"沙箱已重建，未保存的工作区文件可能丢失\"}");
        }

        boolean stopRequested = turnStopWatcher != null
            && turnStopWatcher.isStopRequested(replyId);
        if (stopRequested
                && event instanceof io.agentscope.core.event.AgentResultEvent resultEvent
                && resultEvent.getResult() != null
                && resultEvent.getResult().getGenerateReason()
                    == io.agentscope.core.message.GenerateReason.INTERRUPTED) {
            log.info("[agui] suppress SDK interrupt recovery message (sid={}, rid={})",
                sessionId, replyId);
            return;
        }

        if (event instanceof ToolCallStartEvent start
                && start.getToolCallId() != null && start.getToolCallName() != null) {
            turnBucketKeys.add(start.getToolCallId());
            toolCallNames.put(start.getToolCallId(), start.getToolCallName());
        }

        boolean sandboxOn = sandboxRuntime != null && sandboxRuntime.enabled();
        if (!sandboxOn && workspaceReader != null) {
            if (event instanceof ToolCallDeltaEvent delta
                    && isTool(delta.getToolCallId(), "write_file", null)) {
                turnBucketKeys.add(delta.getToolCallId());
                accumulateWriteFileInput(delta.getToolCallId(), String.valueOf(delta.getDelta()));
            }
            if (event instanceof ToolCallEndEvent end
                    && isTool(end.getToolCallId(), "write_file", null)) {
                syncWriteFileToKv(end.getToolCallId(), userId);
                toolCallNames.remove(end.getToolCallId());
            }
        }

        if (event instanceof ToolResultTextDeltaEvent trd
                && trd.getToolCallId() != null
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            boolean explicitFileTool = isTool(trd.getToolCallId(), "present_file", trd.getToolCallName())
                || isTool(trd.getToolCallId(), "present_files", trd.getToolCallName())
                || isTool(trd.getToolCallId(), "present_url", trd.getToolCallName());
            if (explicitFileTool || fileDelivery().hasExternalUrlAllowlist()) {
                turnBucketKeys.add(trd.getToolCallId());
                accumulatePresentFile(trd.getToolCallId(), String.valueOf(trd.getDelta()));
            }
        }

        if (event instanceof ToolCallStartEvent start) {
            toolSummary.onToolCallStart(start);
        } else if (event instanceof ToolCallDeltaEvent delta) {
            toolSummary.onToolCallDelta(delta);
        } else if (event instanceof ToolResultTextDeltaEvent trd) {
            toolSummary.onToolResultDelta(trd);
        }

        if (event instanceof RequireUserConfirmEvent) {
            log.info("[agui] HITL permission_ask: sessionId={}, tools={}", sessionId,
                ((RequireUserConfirmEvent) event).getToolCalls().stream().map(tc -> tc.getName()).toList());
            if (turnConnectors != null && !turnConnectors.isEmpty()) {
                runtimeService.storeConfirmContext(sessionId, event, turnSkills, turnSystemPrompt,
                    null, turnConnectors);
            } else {
                runtimeService.storeConfirmContext(sessionId, event, turnSkills, turnSystemPrompt);
            }
            if (sandboxLifecycle != null) {
                sandboxLifecycle.onConfirmHold(sessionId);
            }
        }

        if (event.getType() == AgentEventType.AGENT_END
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            if (stopRequested) {
                String paCancel = codec.encodeCustom(sessionId, replyId, "platform.control",
                    Map.of("kind", "cancelled", "reason", "user_stopped"));
                eventBus.emitRaw(sessionId, replyId, "cancelled", paCancel != null ? paCancel : "[]");
            } else if (sandboxOutputAutoPresenter != null
                    && runtimeService.findPendingConfirm(sessionId) == null) {
                emitAutoPresentedSandboxOutputs(sessionId, replyId, userId, forwardedPrefix, emittedFileIds);
            }
        }

        String pa;
        if (AgentEventSseSerializer.isRemoteForwarded(event)) {
            String rawNative = AgentEventSseSerializer.payload(event);
            Object parsedNative = parseJsonOrString(rawNative);
            pa = codec.encodeCustom(sessionId, replyId, "remote_agent_event",
                Map.of("source", event.getSource(), "event", parsedNative));
        } else {
            pa = codec.encode(event, codecCtx);
        }
        if (pa != null && !pa.isEmpty()) {
            eventBus.emitRaw(sessionId, replyId, event.getType().name(), pa);
        } else if (event.getType() == AgentEventType.AGENT_END
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            eventBus.emitRaw(sessionId, replyId, event.getType().name(), "[]");
        }

        if (!AgentEventSseSerializer.isRemoteForwarded(event) && event instanceof ToolCallStartEvent tcStart) {
            var meta = mcpToolRegistrar.resolveToolCallMeta(tcStart.getToolCallName());
            if (meta != null && meta.uiResourceUri() != null && !meta.uiResourceUri().isBlank()) {
                var uiPayload = new LinkedHashMap<String, Object>();
                uiPayload.put("type", "mcp_app_ui");
                uiPayload.put("toolCallId", tcStart.getToolCallId());
                uiPayload.put("toolName", tcStart.getToolCallName());
                uiPayload.put("server", meta.uiServer());
                uiPayload.put("resourceUri", meta.uiResourceUri());
                emitSyntheticAgui(sessionId, replyId, "mcp_app_ui",
                    AgentEventSseSerializer.payload(uiPayload));
            }
        }

        if (event instanceof io.agentscope.core.event.SubagentExposedEvent sub) {
            var subPayload = new LinkedHashMap<String, Object>();
            subPayload.put("type", "subagent_exposed");
            if (sub.getSubagentId() != null) subPayload.put("subagent_id", sub.getSubagentId());
            if (sub.getAgentId() != null) subPayload.put("agent_id", sub.getAgentId());
            if (sub.getSessionId() != null) subPayload.put("session_id", sub.getSessionId());
            if (sub.getLabel() != null) subPayload.put("label", sub.getLabel());
            emitSyntheticAgui(sessionId, replyId, "subagent_exposed",
                AgentEventSseSerializer.payload(subPayload));
        }

        if (event instanceof ToolCallEndEvent e) {
            toolSummary.onToolCallEnd(e);
        } else if (event instanceof ToolResultEndEvent e) {
            toolSummary.onToolResultEnd(e);
        }

        if (event instanceof ToolResultEndEvent tre
                && tre.getToolCallId() != null
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            if (tre.getState() != null && tre.getState() != io.agentscope.core.message.ToolResultState.SUCCESS) {
                presentFileBuffers.remove(tre.getToolCallId());
            } else if (isTool(tre.getToolCallId(), "present_file", tre.getToolCallName())
                    || isTool(tre.getToolCallId(), "present_files", tre.getToolCallName())
                    || isTool(tre.getToolCallId(), "present_url", tre.getToolCallName())) {
                emitFileReady(sessionId, replyId, tre.getToolCallId(), forwardedPrefix, emittedFileIds);
            } else if (fileDelivery().hasExternalUrlAllowlist()) {
                captureAndEmitExternalUrls(sessionId, replyId, userId, tre.getToolCallId(), forwardedPrefix, emittedFileIds);
            }
        }

        if (event.getType() == AgentEventType.AGENT_END
                && !AgentEventSseSerializer.isRemoteForwarded(event)) {
            log.info("[agui] run completed: sessionId={}", sessionId);
            endTurnAndCleanup(lease, sessionId, replyId, turnEnded, turnBucketKeys);
        }
    }

    private void emitStreamError(String sessionId, String replyId, TurnLeaseGuard lease, Throwable e) {
        if (lease.isLost()) {
            return;
        }
        var quotaEx = findQuotaExhausted(e);
        if (quotaEx != null) {
            String pa = codec.encodeRunError(sessionId, replyId, quotaEx.sseFrameJson(), "USER_QUOTA_EXHAUSTED");
            eventBus.emitRaw(sessionId, replyId, "error", pa != null ? pa : "[]");
            recordTurnError(sessionId, replyId, quotaEx.getMessage());
            return;
        }
        if (isTrailingSandboxTeardownError(e)) {
            log.info("[agui] ignore trailing sandbox teardown error (sid={})", sessionId);
            return;
        }
        var sandboxFrame = io.agentmanager.framework.sandbox.opensandbox
            .SandboxFailureClassifier.sseErrorFrame(e);
        if (sandboxFrame != null) {
            String pa = codec.encodeRunError(sessionId, replyId, sandboxFrame, "SANDBOX_CREATE_FAILED");
            eventBus.emitRaw(sessionId, replyId, "error", pa != null ? pa : "[]");
            recordTurnError(sessionId, replyId, "sandbox_create_failed: " + e.getMessage());
            return;
        }
        var errText = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        String pa = codec.encodeRunError(sessionId, replyId, errText, "PLATFORM_ERROR");
        eventBus.emitRaw(sessionId, replyId, "error", pa != null ? pa : "[]");
        recordTurnError(sessionId, replyId, errText);
    }

    private void endTurnAndCleanup(TurnLeaseGuard lease, String sessionId, String replyId,
                                   AtomicBoolean turnEnded, java.util.Set<String> turnBucketKeys) {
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
            for (String toolCallId : turnBucketKeys) {
                toolCallNames.remove(toolCallId);
                presentFileBuffers.remove(toolCallId);
                writeFileInputBuffers.remove(toolCallId);
            }
        });
    }

    private boolean stopIfLeaseLost(TurnLeaseGuard lease, String sessionId, String runId,
                                    FluxSink<ServerSentEvent<String>> sink) {
        if (!lease.isLost()) {
            return false;
        }
        if (lease.tryMarkLostNotified()) {
            log.error("[agui] turn lease lost, stopping writer (sid={})", sessionId);
            if (turnStopWatcher != null) {
                turnStopWatcher.unregister(sessionId, runId);
            }
            String errMsg = lease.isForceReleasing()
                ? "turn_lease_max_lifetime_exceeded: turn exceeded maximum lease lifetime"
                : "turn_lease_lost: this replica lost the turn lease; reconnect to /agui/threads/"
                    + sessionId + "/events for the takeover output";
            sink.next(runErrorSSE(sessionId, runId, errMsg));
            eventBus.abandonSession(sessionId);
            lease.release();
        }
        return true;
    }

    private void emitSyntheticAgui(String sessionId, String replyId, String type, String payload) {
        Object value = null;
        try {
            value = JSON.readTree(payload);
        } catch (Exception ignored) {
        }
        String pa = codec.encodeCustom(sessionId, replyId, type, value);
        if (pa != null && !pa.isEmpty()) {
            eventBus.emitRaw(sessionId, replyId, type, pa);
        }
    }

    private io.agentmanager.framework.service.FileDeliveryService fileDelivery() {
        var cached = cachedFileDelivery;
        if (cached == null) {
            cached = new io.agentmanager.framework.service.FileDeliveryService(fileAssetStore, props);
            cachedFileDelivery = cached;
        }
        return cached;
    }

    private void captureAndEmitExternalUrls(String sessionId, String replyId, String userId,
                                            String toolCallId, String forwardedPrefix,
                                            java.util.Set<String> emittedFileIds) {
        var buf = presentFileBuffers.remove(toolCallId);
        if (buf == null) return;
        String raw;
        synchronized (buf) { raw = buf.toString(); }
        var delivery = fileDelivery();
        for (var asset : delivery.captureExternalUrls(userId, raw)) {
            if (emittedFileIds != null && !emittedFileIds.add(asset.id())) {
                continue;
            }
            var payload = delivery.buildFileReadyPayload(asset, forwardedPrefix);
            emitSyntheticAgui(sessionId, replyId, "file_ready",
                AgentEventSseSerializer.payload(payload));
            delivery.bindToSessionIfUnowned(asset, sessionId, replyId);
            log.info("[agui] auto file_ready emitted for {} (sid={})", asset.fileName(), sessionId);
        }
    }

    private void emitAutoPresentedSandboxOutputs(String sessionId, String replyId, String userId,
                                                 String forwardedPrefix, java.util.Set<String> emittedFileIds) {
        var delivery = fileDelivery();
        for (var rawAsset : sandboxOutputAutoPresenter.collectUnpresentedOutputs(sessionId, userId)) {
            var asset = delivery.resolveDelivery(rawAsset, sessionId, replyId, true);
            if (asset == null || (emittedFileIds != null && !emittedFileIds.add(asset.id()))) {
                continue;
            }
            var payload = delivery.buildFileReadyPayload(asset, forwardedPrefix);
            emitSyntheticAgui(sessionId, replyId, "file_ready",
                AgentEventSseSerializer.payload(payload));
            log.info("[agui] auto-present file_ready emitted for {} (sid={})", asset.fileName(), sessionId);
        }
    }

    private void emitFileReady(String sessionId, String replyId, String toolCallId,
                               String forwardedPrefix, java.util.Set<String> emittedFileIds) {
        var buf = presentFileBuffers.remove(toolCallId);
        if (buf == null) return;
        String json;
        synchronized (buf) { json = buf.toString(); }
        try {
            var node = JSON.readTree(json);
            if (node != null && node.isTextual()) {
                node = JSON.readTree(node.asText());
            }
            if (node != null && node.has("error")) {
                return;
            }
            if (node != null && node.has("files") && node.get("files").isArray()) {
                for (var item : node.get("files")) {
                    emitSingleAguiFileReadyNode(item, sessionId, replyId, forwardedPrefix, emittedFileIds);
                }
                return;
            }
            if (node == null || !node.isObject() || !node.has("file_id")) {
                log.warn("[agui] file tool result missing file_id, skip file_ready (sid={})", sessionId);
                return;
            }
            emitSingleAguiFileReadyNode(node, sessionId, replyId, forwardedPrefix, emittedFileIds);
        } catch (Exception e) {
            log.warn("[agui] file_ready synthesis failed: {}", e.getMessage());
        }
    }

    private void emitSingleAguiFileReadyNode(com.fasterxml.jackson.databind.JsonNode node,
                                             String sessionId, String replyId,
                                             String forwardedPrefix, java.util.Set<String> emittedFileIds) {
        if (node == null || !node.has("file_id")) {
            return;
        }
        var fileId = node.get("file_id").asText();
        if (emittedFileIds != null && emittedFileIds.contains(fileId)) {
            return;
        }
        var fileName = node.has("file_name") && !node.get("file_name").isNull()
            ? node.get("file_name").asText() : "file";
        var mimeType = node.has("mime_type") && !node.get("mime_type").isNull()
            ? node.get("mime_type").asText() : null;
        long size = node.has("size") ? node.get("size").asLong() : 0;
        var existing = fileAssetStore != null ? fileAssetStore.get(fileId) : java.util.Optional.<FileAssetStore.FileAsset>empty();
        if (existing != null && existing.isPresent()) {
            var resolved = fileDelivery().resolveDelivery(existing.get(), sessionId, replyId, false);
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
        if (emittedFileIds != null && !emittedFileIds.add(fileId)) {
            return;
        }
        var payload = fileDelivery().buildFileReadyPayload(fileId, fileName, mimeType, size, forwardedPrefix);
        emitSyntheticAgui(sessionId, replyId, "file_ready",
            AgentEventSseSerializer.payload(payload));
    }

    private void accumulatePresentFile(String toolCallId, String delta) {
        if (toolCallId == null) return;
        var buf = presentFileBuffers.computeIfAbsent(toolCallId, k -> new StringBuilder());
        synchronized (buf) {
            int room = PRESENT_FILE_BUFFER_MAX - buf.length();
            if (room <= 0) {
                return;
            }
            buf.append(delta.length() > room ? delta.substring(0, room) : delta);
        }
    }

    private void accumulateWriteFileInput(String toolCallId, String delta) {
        if (toolCallId == null) return;
        var buf = writeFileInputBuffers.computeIfAbsent(toolCallId, k -> new StringBuilder());
        synchronized (buf) {
            if (buf.length() + delta.length() > 2 * 1024 * 1024) {
                return;
            }
            buf.append(delta);
        }
    }

    private void syncWriteFileToKv(String toolCallId, String userKey) {
        var buf = writeFileInputBuffers.remove(toolCallId);
        if (buf == null || userKey == null || userKey.isBlank() || workspaceReader == null) return;
        String json;
        synchronized (buf) { json = buf.toString(); }
        try {
            var node = JSON.readTree(json);
            if (node == null) return;
            var pathNode = node.has("path") ? node.get("path")
                : node.has("file_path") ? node.get("file_path") : null;
            var contentNode = node.has("content") ? node.get("content") : null;
            if (pathNode == null || contentNode == null) return;
            var relPath = pathNode.asText().replace('\\', '/');
            if (relPath.startsWith("/workspace/")) relPath = relPath.substring("/workspace/".length());
            else if (relPath.startsWith("/")) relPath = relPath.substring(1);
            if (relPath.contains("..")) return;
            long maxKvBytes = props.file() != null ? props.file().presentMaxMb() * 1024L * 1024L : 50L * 1024L * 1024L;
            var content = contentNode.asText();
            if (content.length() > maxKvBytes) return;
            workspaceReader.writeWorkspaceFile(userKey, relPath, content);
        } catch (Exception e) {
            log.debug("[agui] write_file KV sync failed (toolCallId={}): {}", toolCallId, e.getMessage());
        }
    }

    private void clearTurnIntent(String sessionId, String replyId) {
        if (turnIntentStore != null) {
            turnIntentStore.clear(sessionId, replyId);
        }
    }

    private void failTurnIntent(String sessionId, String replyId, String error) {
        if (turnIntentStore != null) {
            turnIntentStore.fail(sessionId, replyId, error, TURN_INTENT_FAILED_TTL);
        }
    }

    private void recordTurnError(String sessionId, String replyId, String message) {
        if (sessionMessageStore == null || message == null || message.isBlank()) {
            return;
        }
        try {
            var text = io.agentmanager.framework.service.StateDataParser.maskSensitiveTextBounded(message, 500);
            sessionMessageStore.archiveTurnError(sessionId, replyId, "⚠️ 本次执行失败：" + text);
        } catch (Exception ex) {
            log.debug("[agui] recordTurnError failed (sid={}): {}", sessionId, ex.getMessage());
        }
    }

    private static io.agentmanager.framework.sandbox.opensandbox.UserQuotaExhaustedException findQuotaExhausted(
            Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof io.agentmanager.framework.sandbox.opensandbox.UserQuotaExhaustedException q) {
                return q;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    private static boolean isTrailingSandboxTeardownError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && msg.contains("No active sandbox")) return true;
        }
        return false;
    }

    private long stopPollIntervalMs() {
        return turnStopSettings != null ? turnStopSettings.pollIntervalMs() : 1_000L;
    }

    private boolean isTool(String toolCallId, String expected, String eventToolName) {
        if (toolCallId == null) {
            return false;
        }
        String registered = toolCallNames.get(toolCallId);
        return expected.equals(registered != null ? registered : eventToolName);
    }

    private static ServerSentEvent<String> commentFrame() {
        return ServerSentEvent.<String>builder().comment("hb").build();
    }

    private Flux<ServerSentEvent<String>> heartbeatFlux() {
        return Flux.interval(heartbeatInterval)
            .map(i -> commentFrame());
    }

    static ServerSentEvent<String> cancelledControlSSE(String threadId, String runId, String reason) {
        String data;
        try {
            data = ENCODER.encodeToJson(new io.agentscope.core.agui.event.AguiEvent.Custom(
                threadId, runId, "platform.control", Map.of("kind", "cancelled", "reason", reason)));
        } catch (Exception e) {
            data = "{\"type\":\"CUSTOM\",\"threadId\":\"" + threadId + "\",\"runId\":\"" + runId
                + "\",\"name\":\"platform.control\",\"value\":{\"kind\":\"cancelled\",\"reason\":\"" + reason + "\"}}";
        }
        return ServerSentEvent.<String>builder().data(data).build();
    }

    static String extractRemoteConfirmKey(List<AguiResumeDTO> resumes) {
        if (resumes == null) {
            return null;
        }
        for (var r : resumes) {
            if (r == null) continue;
            if (r.payload() != null && r.payload().get("confirmKey") instanceof String ck
                    && !ck.isBlank()
                    && !io.agentmanager.framework.service.ConfirmContextStore.LOCAL_KEY.equals(ck.trim())) {
                return ck.trim();
            }
            if (r.interruptId() != null && r.interruptId().startsWith(
                    io.agentmanager.framework.service.RemoteConfirmBridge.CONFIRM_KEY_PREFIX)) {
                int last = r.interruptId().lastIndexOf(':');
                if (last > io.agentmanager.framework.service.RemoteConfirmBridge.CONFIRM_KEY_PREFIX.length()) {
                    return r.interruptId().substring(0, last);
                }
            }
        }
        return null;
    }

    private static Object parseJsonOrString(String raw) {
        if (raw == null) return Map.of();
        try {
            return JSON.readTree(raw);
        } catch (Exception e) {
            return raw;
        }
    }

    static ServerSentEvent<String> customControlSSE(String threadId, String runId, String name, Object value) {
        String data;
        try {
            data = ENCODER.encodeToJson(new io.agentscope.core.agui.event.AguiEvent.Custom(
                threadId, runId, name, value));
        } catch (Exception e) {
            data = "{\"type\":\"CUSTOM\",\"threadId\":\"" + threadId + "\",\"runId\":\"" + runId
                + "\",\"name\":\"" + name + "\",\"value\":null}";
        }
        return ServerSentEvent.<String>builder().data(data).build();
    }

    static ServerSentEvent<String> runStartedSSE(String threadId, String runId) {
        String data;
        try {
            data = ENCODER.encodeToJson(new io.agentscope.core.agui.event.AguiEvent.RunStarted(
                threadId, runId));
        } catch (Exception e) {
            data = "{\"type\":\"RUN_STARTED\",\"threadId\":\"" + threadId + "\",\"runId\":\"" + runId + "\"}";
        }
        return ServerSentEvent.<String>builder().data(data).build();
    }

    static ServerSentEvent<String> runFinishedSSE(String threadId, String runId) {
        String data;
        try {
            data = ENCODER.encodeToJson(new io.agentscope.core.agui.event.AguiEvent.RunFinished(
                threadId, runId));
        } catch (Exception e) {
            data = "{\"type\":\"RUN_FINISHED\",\"threadId\":\"" + threadId + "\",\"runId\":\"" + runId + "\"}";
        }
        return ServerSentEvent.<String>builder().data(data).build();
    }

    static ServerSentEvent<String> runErrorSSE(String threadId, String runId, String message) {
        return runErrorSSE(threadId, runId, message, "PLATFORM_ERROR");
    }

    static ServerSentEvent<String> runErrorSSE(String threadId, String runId, String message, String code) {
        String data;
        try {
            data = ENCODER.encodeToJson(
                new io.agentscope.core.agui.event.AguiEvent.RunError(threadId, runId,
                    message, code));
        } catch (Exception e) {
            data = "{\"type\":\"RUN_ERROR\",\"threadId\":\"" + threadId
                + "\",\"runId\":\"" + runId + "\",\"code\":\"" + code
                + "\",\"message\":" + AgentEventSseSerializer.jsonEsc(message) + "}";
        }
        return ServerSentEvent.<String>builder().data(data).build();
    }

    int bucketEntryCount() {
        return toolCallNames.size() + presentFileBuffers.size() + writeFileInputBuffers.size();
    }
}
