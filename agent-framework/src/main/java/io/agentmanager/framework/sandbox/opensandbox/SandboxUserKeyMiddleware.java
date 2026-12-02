package io.agentmanager.framework.sandbox.opensandbox;

import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.service.SessionKeyResolver;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import reactor.core.publisher.Flux;

/**
 * 沙箱用户 key 注入 middleware。
 *
 * 框架内部文件操作（memory_save 等）调用沙箱 exec 时 RuntimeContext 为空（实测），
 * OpenSandbox 无法从 exec 获取 userId。本 middleware 在 agent 调用链（onAgent）上
 * 把生效 userKey 注入 OpenSandboxFilesystemSpec 的 ThreadLocal，
 * 与 SandboxLifecycleMiddleware.acquire（创建/恢复沙箱）在同一订阅链顺序执行，
 * OpenSandboxClient.create/resume 时读取并绑定到沙箱实例，供 stop() 回写使用。
 * 同时作为上传文件注入兜底（acquire 可能先于本 middleware 拿不到 userKey）。
 *
 * <p>userKey 解析经 {@link SessionKeyResolver}（与 MCP McpMeta 注入、LLM-calls 记录键
 * 同一翻译层）：Channel 链路（/threads/chat 经 ChatUiChannel 网关）ctx.userId 是网关
 * peer（=前端 sessionId）、ctx.sessionId 是共享 gw-hash，原样使用会让 per-user 技能
 * 物化/回写退化为 per-session 命名空间（issue #52）；A2A / invoke 链路反查未命中时
 * 退化为旧行为（userId 优先，空则 sessionId），保持注入与回写同一命名空间。
 */
public class SandboxUserKeyMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(SandboxUserKeyMiddleware.class);

    private final OpenSandboxFilesystemSpec spec;
    private final SessionKeyResolver sessionKeyResolver;
    private final java.util.function.Supplier<io.agentmanager.framework.service.SandboxOutputAutoPresenter> outputAutoPresenterSupplier;

    public SandboxUserKeyMiddleware(OpenSandboxFilesystemSpec spec) {
        this(spec, null);
    }

    public SandboxUserKeyMiddleware(OpenSandboxFilesystemSpec spec, SessionKeyResolver sessionKeyResolver) {
        this(spec, sessionKeyResolver, () -> null);
    }

    public SandboxUserKeyMiddleware(OpenSandboxFilesystemSpec spec,
                                    SessionKeyResolver sessionKeyResolver,
                                    java.util.function.Supplier<io.agentmanager.framework.service.SandboxOutputAutoPresenter> outputAutoPresenterSupplier) {
        this.spec = spec;
        this.sessionKeyResolver = sessionKeyResolver;
        this.outputAutoPresenterSupplier = outputAutoPresenterSupplier != null ? outputAutoPresenterSupplier : () -> null;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        if (ctx != null) {
            var userKey = resolveUserKey(ctx);
            spec.setPendingUserKey(userKey);
            // 沙箱生命周期记账会话键（sandbox-pool-opensandbox-design §4.2，尽力兜底）：
            // 主注入点在守卫 tryEnter 同线程（覆盖写，acquire 必经）；此处 Channel 链路
            // ctx.userId=网关 peer（=前端 sid，=turn_lease 键）、A2A 链路=真实用户，
            // 与守卫注入同值——守卫失效组合下的兜底窗口。同一值也是上传注入的会话过滤键
            // （issue #345：与 file_asset.session_id 的 bind-at-use 绑定值同命名空间）
            var pendingSessionId = resolvePendingSessionId(ctx);
            spec.setPendingSessionId(pendingSessionId);
            // SDK 技能缓存 scope（.skills-cache/<scope>）：与 HarnessSkillMiddleware.scopeKeyFor 同源，
            // 用于沙箱投影只投放当前会话的 scope 目录（否则整棵 .skills-cache 历史 scope 全灌进容器）
            var skillScope = SkillCacheScope.scopeSegment(ctx);
            if (skillScope != null) {
                spec.setPendingSkillScope(skillScope);
            }
            // 注入兜底：acquire（create/resume）可能先于本 middleware 且拿不到 userKey，
            // 此处沙箱实例已就绪 + userKey 已确定 → 绑定并注入（幂等，见 file-upload-download-plan §6.2）
            // 本 turn 沙箱由 HarnessAgent.wrappedCall/wrappedStream 的 acquireForCall 预置在
            // RuntimeContext（SandboxAcquireResult，失败路径置 null）——禁止回退进程级
            // 「最近沙箱」指针：多用户并发下会指向他人沙箱，造成误重绑/误注入/present_file 误拒
            var acquire = ctx.get(io.agentscope.harness.agent.sandbox.SandboxAcquireResult.class);
            var sandbox = acquire != null && acquire.getSandbox() instanceof OpenSandbox osb ? osb : null;
            log.info("[sandbox-userkey] onAgent: key={}, turnSandbox={}", userKey,
                sandbox != null ? sandbox.getOsbState().getSandboxId() : "null");
            if (sandbox != null) {
                if (userKey != null && !userKey.isBlank()) {
                    sandbox.setUserKey(userKey);
                }
                if (pendingSessionId != null && !pendingSessionId.isBlank()) {
                    sandbox.setSessionId(pendingSessionId);
                }
                if (skillScope != null) {
                    sandbox.setSkillCacheScope(skillScope);
                }
                var store = spec.getFileAssetStore();
                var sandboxId = sandbox.getOsbState().getSandboxId();
                if (store != null && pendingSessionId != null && !pendingSessionId.isBlank()) {
                    // reset 仅在新沙箱代执行（每次 create 即换代）：旧容器注入状态回滚 pending →
                    // 本 turn 重新注入；按会话单条件回滚（issue #345，user 维度会波及他 session 行）。
                    // 同沙箱代重复 onAgent（多实例竞争）不再 reset，防循环；换代索引按会话键
                    // （issue #413：旧 userKey 键被同用户他会话翻转 → 回原会话误判换代冗余 reset）。
                    // 误判换代的代价不是幂等覆写而是数据丢失（原始字节覆盖容器内已修改上传件），
                    // 跨副本/重启/LRU 淘汰的裁决由 isInjectedOnSandbox 内部经 ResetMarkStore
                    // 共享层兜住（评审 g1）：命中=同代已 reset，此处整块跳过
                    if (!spec.isInjectedOnSandbox(pendingSessionId, sandboxId)) {
                        var rolledBack = store.resetInjectedToPending(pendingSessionId);
                        // 确有行回滚才失效实例注入备忘（issue #413 B-13a）：wrapReused/resume 换代后
                        // pendingEmptyChecked/uploadsInjected 短路会吞掉重注入批次；n=0 不失效，
                        // 保住 P2-16 每 call 一次 file_asset 查询的稳态节流
                        if (rolledBack > 0) {
                            sandbox.invalidatePendingUploadMemo();
                        }
                        // 记账=「重置已成功执行」的事实记录（issue #497）：DB 瞬时失败（-1）时
                        // 重置未真正执行，写入 7 天 ResetMark 会让后续所有 turn/副本永久跳过
                        // reset（历史上传件在重建容器内永久缺失）——仅 DB 更新确证成功（>=0）
                        // 才记账，失败 turn 本代保持未记账，下 turn isInjectedOnSandbox miss 重试
                        if (rolledBack >= 0) {
                            spec.markInjectedOnSandbox(pendingSessionId, sandboxId);
                        }
                    }
                }
                sandbox.injectPendingUploads();
                // 会话开始物化 L4：把管理面写入/从包内下发的用户技能投影进容器，
                // 否则沙箱档会话读的仍是容器内旧副本（管理面只写 KV，不回注容器）
                sandbox.materializeUserSkills();
                var autoPresenter = outputAutoPresenterSupplier.get();
                if (autoPresenter != null && pendingSessionId != null && !pendingSessionId.isBlank()) {
                    autoPresenter.recordTurnStart(pendingSessionId, sandbox);
                }
            }
            // 立即清除 ThreadLocal：本 turn 已把 userKey 直接绑定到沙箱实例，残留值会被
            // 同线程下个 turn 的 create/bindUserKey 消费（实测：错误 uid 抢先触发 create 路径
            // materializeUserSkills 置位实例 flag → 正确 uid 的物化被静默跳过）
            spec.clearPendingUserKey();
            spec.clearPendingSkillScope();
            spec.takePendingSessionId();   // 同款清理：残留 sid 会污染下个 turn 的生命周期记账
        }
        return next.apply(input);
    }

    /**
     * 解析沙箱隔离键（业务用户键）：session_user 反查真实 userId，
     * 反查不可用/未命中时降级旧行为（userId 优先，空则 sessionId）。
     * SessionKeyResolver 内部 fail-soft（查库异常返回 null），此处不再包 try/catch。
     */
    private String resolveUserKey(RuntimeContext ctx) {
        if (sessionKeyResolver != null) {
            var real = sessionKeyResolver.realUserId(ctx);
            if (real != null && !real.isBlank()) {
                return real;
            }
        }
        var userId = ctx.getUserId();
        if (userId != null && !userId.isBlank()) {
            return userId;
        }
        var sessionId = ctx.getSessionId();
        return sessionId != null && !sessionId.isBlank() ? sessionId : null;
    }

    private String resolvePendingSessionId(RuntimeContext ctx) {
        if (sessionKeyResolver != null) {
            var canonical = sessionKeyResolver.canonicalSessionId(ctx);
            if (canonical != null && !canonical.isBlank()) {
                return canonical;
            }
        }
        return ctx.getUserId() != null && !ctx.getUserId().isBlank()
            ? ctx.getUserId() : ctx.getSessionId();
    }
}
