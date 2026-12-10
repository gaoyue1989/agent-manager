package io.agentmanager.framework.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;

import io.agentmanager.framework.config.AgentRedisProperties;

import io.agentmanager.framework.model.OafConfig;
import io.agentmanager.framework.sandbox.opensandbox.OpenSandboxFilesystemSpec;
import io.agentmanager.framework.sandbox.opensandbox.WorkspaceSyncService;
import io.agentmanager.framework.service.*;
import io.agentscope.extensions.mysql.state.MysqlAgentStateStore;
import io.agentscope.extensions.mysql.store.JdbcStore;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;

@Configuration
public class AgentScopeConfig {
    private static final Logger log = LoggerFactory.getLogger(AgentScopeConfig.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.service.SandboxOutputAutoPresenter> outputAutoPresenterProvider;

    /**
     * SDK 遮蔽生效自检（sdk-stager-shadow-design C-3，issue #426）：断言运行期加载的
     * MarketplaceStager 是本仓库遮蔽类而非 SDK jar 原版。两条判据均运行期求值，与编译期解耦：
     * <ol>
     *   <li>反射读 {@code SHADOW_MARKER}：仅遮蔽类声明此字段，原版类被加载即失败；字面量比对
     *       不可用——javac 把常量引用内联为 ldc，运行期不访问字段（实测原实现的失效形态）</li>
     *   <li>CodeSource 不得来自 agentscope-harness jar：遮蔽类由 BOOT-INF/classes（fat jar）/
     *       target/classes（本地与单测）加载，classpath 顺序回归时 SDK jar 胜出</li>
     * </ol>
     * package-private 供单测以无该字段的异类验证负分支。
     */
    static void verifyShadowActive(Class<?> shadowClass) {
        String marker;
        try {
            marker = (String) shadowClass.getField("SHADOW_MARKER").get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("SDK MarketplaceStager shadow INACTIVE: loaded class ("
                + shadowClass.getName() + ") has no SHADOW_MARKER field — original SDK jar wins "
                + "the classpath, shadow regressed", e);
        }
        var cs = shadowClass.getProtectionDomain().getCodeSource();
        var location = cs != null ? cs.getLocation().toString() : "";
        if (location.contains("agentscope-harness")) {
            throw new IllegalStateException("SDK MarketplaceStager shadow INACTIVE: class loaded from "
                + "SDK jar (" + location + ") — classpath order regressed");
        }
        log.info("SDK MarketplaceStager shadow active (marker={}, codeSource={})", marker, location);
    }

    /**
     * 沙箱文件系统（SandboxRuntime.enabled() 时装配，issue #27）。
     * enabled 生效值经 SandboxRuntime 三层裁决（SANDBOX_ENABLED env 显式 > OAF 包声明
     * config.sandbox.enabled > yml 默认）。装配两个 harness 官方能力：
     * - workspaceProjectionEnabled：投影开关（SANDBOX_PROJECTION_ENABLED，默认 true）
     * - executionGuard：Redis 版 SandboxExecutionGuard（SANDBOX_GUARD_ENABLED，默认 true）
     */
    @Bean
    public OpenSandboxFilesystemSpec sandboxFilesystemSpec(
        SandboxConfig config,
        io.agentmanager.framework.service.SandboxRuntime sandboxRuntime,
        io.agentmanager.framework.service.WorkspaceReader workspaceReader,
        WorkspaceSyncService workspaceSyncService,
        io.agentmanager.framework.service.FileAssetStore fileAssetStore,
        io.agentmanager.framework.service.SkillManageService skillManageService,
        io.agentmanager.framework.sandbox.opensandbox.SkillBundleService skillBundleService,
        io.agentmanager.framework.service.storage.FileStorage fileStorage,
        SessionUserStore sessionUserStore,
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.redis.RedisConnectionFacade> redisFacadeProvider,
        org.springframework.beans.factory.ObjectProvider<SandboxLifecycleConfig> lifecycleConfigProvider,
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager> lifecycleManagerProvider,
        org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> farmMeterRegistryProvider,
        OafConfig oafConfig
    ) {
        if (!sandboxRuntime.enabled()) {
            log.info("Sandbox disabled (SandboxRuntime), using RemoteFilesystemSpec mode");
            return null;
        }
        log.info("Sandbox enabled, assembling OpenSandboxFilesystemSpec (server={}, image={})",
            config.opensandbox().serverUrl(), config.image());
        // 关闸可观测（issue #392）：总闸缺省已对齐 /skills-store，走到这里仍为关闸形态
        // （空 = 直改 CM/Deployment 的显式置空；off = 平台表单可送达的显式关闸——平台 env
        // 写路径空串=删除，置空送不出）——均为知情关闸，包技能不投放（PR-4b 后无回落）。
        // 知情选择不做 per-call 打点/记忆位，进程级一条 WARN 即可；关闸判定与 SkillsFarm
        // 共用单一谓词（OpenSandboxClientOptions.skillsSharedStoreOff）
        if (io.agentmanager.framework.sandbox.opensandbox.OpenSandboxClientOptions
                .skillsSharedStoreOff(config.skillsSharedStore())) {
            log.warn("SANDBOX_SKILLS_SHARED_STORE is explicitly disabled (empty or 'off'): skills "
                + "farm master switch is OFF — package skills will NOT be delivered to sandboxes");
        } else {
            validateFallbackConfig(config);
        }
        // 业务规范键解析（issue #52）：Channel 链路 ctx.userId 是网关 peer（=前端 sessionId），
        // 沙箱 userKey 须经 session_user 反查真实用户，否则 per-user 技能物化/回写退化为
        // per-session 命名空间。与 HarnessAgentFactory 的 LLM 记录/span 翻译同一实现（memo 共享）。
        var sessionKeyResolver = new SessionKeyResolver(sessionUserStore, oafConfig.slug());
        var spec = new OpenSandboxFilesystemSpec()
            .serverUrl(config.opensandbox().serverUrl())
            .apiKey(config.opensandbox().apiKey())
            .image(config.image())
            .timeout(Duration.ofMinutes(config.timeoutMinutes()))
            // 建箱/管理面 HTTP 请求超时（oa-1110-repro-fixes-design §2.3b）：并发建箱高峰
            // 上游排队放大（实测 1.5s→13.2s），与 create 重试叠加消化；0/负值 = 走 SDK 默认
            .requestTimeout(config.requestTimeoutSeconds() > 0
                ? Duration.ofSeconds(config.requestTimeoutSeconds()) : null)
            .entrypoint(config.entrypoint())
            .resource(Map.of(
                "cpu", String.valueOf(config.cpuCount()),
                "memory", config.memoryMb() + "Mi"
            ))
            .environment(Map.of(
                "EXECD_API_GRACE_SHUTDOWN", config.execdGraceShutdown().toMillis() + "ms"
            ))
            .workspaceReader(workspaceReader)
            .workspaceSyncService(workspaceSyncService)
            .fileAssetStore(fileAssetStore)
            .fileStorage(fileStorage)
            .isolationScope(IsolationScope.USER)
            .skillsSharedStore(config.skillsSharedStore())
            .skillsFallbackMode(config.skillsFallbackMode())
            .skillsFallbackStoreDir(config.skillsFallbackStoreDir())
            .skillsFallbackMaxBytes(config.skillsFallbackMaxBytes())
            .skillsFallbackMaxConcurrency(config.skillsFallbackMaxConcurrency())
            .skillsFallbackAcquireTimeoutMs(config.skillsFallbackAcquireTimeoutMs())
            .skillsFallbackOnVersionMismatch(config.skillsFallbackOnVersionMismatch())
            .skillsFallbackSemaphore(new java.util.concurrent.Semaphore(Math.max(1, config.skillsFallbackMaxConcurrency())))
            .skillBundleService(skillBundleService)
            .farmMeterRegistry(farmMeterRegistryProvider.getIfAvailable())
            .skillRevisionGateEnabled(sandboxRuntime.skillRevisionGateEnabled())
            .syncSnapshotDiffEnabled(sandboxRuntime.syncSnapshotDiffEnabled());
        // 遮蔽生效自检（sdk-stager-shadow-design C-3，issue #426）：运行期加载的必须是遮蔽类
        // 而非 SDK jar 原版——遮蔽失效 = 宿主写盘静默回归，启动即硬失败
        verifyShadowActive(io.agentscope.harness.agent.skill.runtime.MarketplaceStager.class);
        spec.setSessionKeyResolver(sessionKeyResolver);
        // 技能禁用投放过滤（oa-1110-repro-fixes-design §2.1a）：scoped .skills-cache 投放前按
        // L2 禁用集 + L4 用户标记过滤候选目录并清理容器残留——堵「load_skill_through_path
        // 已拦截、容器内文件仍可 read_file/execute 直读」的旁路；checker 全程 fail-soft
        spec.skillDisabledChecker(new io.agentmanager.framework.sandbox.opensandbox.ManagedSkillDisabledChecker(
            skillManageService, workspaceReader));
        // 工作区投影开关（issue #27 缓解项）：SANDBOX_PROJECTION_ENABLED=false 时 sandbox start
        // 不再 hydrate 投影目录，降低每轮对话的沙箱同步开销（skills 依赖强的包不要关）
        spec.workspaceProjectionEnabled(sandboxRuntime.projectionEnabled());
        // 技能缓存投影收窄（方案 1）：SDK 默认根含整棵 .skills-cache，按 scope 分片且跨会话/
        // 跨用户共享，整棵投影会把所有历史 scope 灌进容器（体积大 + 跨用户泄漏）。此处从 SDK
        // 投影根剔除 .skills-cache，改由 OpenSandbox.hydrateScopedSkillCache 只投放当前会话
        // scope（.skills-cache/<scope>）并清理容器内其它 scope 残留。
        spec.workspaceProjectionRoots(List.of("AGENTS.md", "skills", "subagents", "knowledge"));
        // 并发执行守卫（issue #27c，官方 §9 对 USER 范围的建议）：Redis SET NX 串行化同用户
        // 的沙箱获取，消解并发 hydrate 互踩与端口竞态的触发面；Redis 不可用时守卫内部 fail-open。
        // 锁键经 session_user 反查真实用户（Channel 链路 key.value 是网关 peer=前端 sessionId，
        // 直接组键会让 USER 串行化退化为每会话一把，2026-10-16 实测确认）；无 store 时回退原值
        // 2026-10-21：per-session agent 隔离开启后 slot 已按会话分（Channel=前端 sid），锁粒度
        // 跟随 slot（sessionGranularLocks=true），否则同用户多会话在各自独立 slot 上互相排队
        // 换代 reset 记账跨副本共享层（issue #413 评审 g1）：「(会话, 沙箱代) 已 reset」放 Redis，
        // 会话轮转到新副本/Pod 重启/LRU 淘汰丢 Pod 级标记后不再误判换代——否则 DB 行回滚 +
        // 重注入以原始上传字节覆写容器内已被 agent 修改的上传件（静默数据丢失）；fail-open
        // 同 ScopedFingerprintStore（不可用回落 Pod 级=现行为，重复 reset 幂等不漏注入）
        var sandboxRedisFacade = redisFacadeProvider.getIfAvailable();
        if (sandboxRedisFacade != null) {
            spec.resetMarkStore(new io.agentmanager.framework.sandbox.opensandbox.ResetMarkStore(sandboxRedisFacade));
        }
        var guardEnabled = sandboxRuntime.guardEnabled();
        io.agentmanager.framework.sandbox.opensandbox.RedisSandboxExecutionGuard guard = null;
        if (guardEnabled) {
            var redisFacade = redisFacadeProvider.getIfAvailable();
            if (redisFacade != null) {
                // scoped 指纹跨副本共享层（first-llm-latency 缺口④）：sandboxId|scope → 指纹放
                // Redis，同会话轮转到新副本不再重付 50MB 慢路径；fail-open（不可用回落 Pod 级）
                spec.sharedFingerprintStore(new io.agentmanager.framework.sandbox.opensandbox.ScopedFingerprintStore(redisFacade));
                var sessionGranular = sandboxRuntime.sessionAgentIsolationEnabled();
                guard = new io.agentmanager.framework.sandbox.opensandbox.RedisSandboxExecutionGuard(
                    redisFacade, sandboxRuntime.guardLeaseSeconds() * 1000L, sessionUserStore, sessionGranular);
                spec.executionGuard(guard);
                log.info("SandboxExecutionGuard enabled (scope=USER, lockGranularity={}, leaseTtl={}s)",
                    sessionGranular ? "per-session(slot-aligned)" : "per-real-user", sandboxRuntime.guardLeaseSeconds());
            } else {
                log.warn("SandboxExecutionGuard requested (SANDBOX_GUARD_ENABLED) but no RedisConnectionFacade bean — running unguarded");
            }
        }
        // 请求级 userId 注入：middleware 与 acquire 同一订阅链，顺序执行
        spec.setUserKeyMiddleware(new io.agentmanager.framework.sandbox.opensandbox.SandboxUserKeyMiddleware(
            spec, sessionKeyResolver, outputAutoPresenterProvider != null ? outputAutoPresenterProvider::getIfAvailable : () -> null));
        // 沙箱生命周期装配（sandbox-pool-opensandbox-design §4.7/§4.9，PR-D）：
        // lifecycle 开启时构建 Store/Registry/Manager 三件套并注入 spec（client/stop()/guard
        // 经 spec 取用）；guard 是生命周期身份捕获的前置条件（评审 d3）：guard 关闭=Noop 守卫
        // → tryEnter 注入点消失 → acquire 时 sid 为空 → ① 恒 miss 每轮新建 → 配额被孤儿
        // 绑定占满出假 409——此处 fail-fast 早失败早发现，不接受静默退化。
        var lifecycle = lifecycleConfig(lifecycleConfigProvider);
        if (lifecycle.enabled()) {
            validateLifecycle(config, lifecycle);
            if (guard == null) {
                throw new IllegalStateException(
                    "SANDBOX_LIFECYCLE_ENABLED=true requires SANDBOX_GUARD_ENABLED=true with a usable RedisConnectionFacade "
                        + "(lifecycle identity capture runs on guard tryEnter thread; guard off = capture point gone = "
                        + "every acquire misses ① and quota fills with orphan bindings). Either enable the guard or set "
                        + "SANDBOX_LIFECYCLE_ENABLED=false.");
            }
            // 三件套为独立 @Bean（控制器/debug 端点/清理任务按类型注入，普通 new 的对象 Spring 不可见）：
            // manager 缺失即装配自洽被破坏，fail-fast 拒绝静默降级
            var manager = lifecycleManagerProvider.getIfAvailable();
            if (manager == null) {
                throw new IllegalStateException(
                    "SandboxLifecycle enabled but SandboxLifecycleManager bean missing (assembly broken; "
                        + "check sandboxBindingStore/sandboxRenewalRegistry bean conditions)");
            }
            spec.setLifecycleManager(manager);
            guard.setLifecycleIdentitySpec(spec);   // 守卫 tryEnter 同线程注入捕获点（§4.2）
            log.info("SandboxLifecycle enabled (quota={}, ttlMinutes={}, renewInterval={}s, holdMinutes={}m, poolRef={})",
                lifecycle.userQuota(), config.timeoutMinutes(), lifecycle.renewIntervalSeconds(),
                lifecycle.confirmHoldMinutes(), lifecycle.poolRef());
        }
        return spec;
    }

    /**
     * 沙箱生命周期三件套 @Bean（须为 Spring bean——DebugApiController/ChatStreamController/
     * ConfirmController/AguiRunController/SessionCleanupService/SandboxLocator 均按类型注入；
     * 普通对象 Spring 不可见，注入点全部静默落空，2026-11-08 本地 lifecycle 组冒烟实锤）。
     * 条件与 sandboxFilesystemSpec 同源：sandboxRuntime.enabled() && lifecycle.enabled()，
     * 不满足返回 null（NullBean——注入点 required=false 落 null，生命周期旁路）。
     */
    @Bean
    public io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore sandboxBindingStore(
        DataSource dataSource,
        DbTableNames tableNames,
        io.agentmanager.framework.service.SandboxRuntime sandboxRuntime,
        org.springframework.beans.factory.ObjectProvider<SandboxLifecycleConfig> lifecycleConfigProvider
    ) {
        var lifecycle = lifecycleConfig(lifecycleConfigProvider);
        if (!sandboxRuntime.enabled() || !lifecycle.enabled()) {
            return null;
        }
        return new io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore(dataSource, tableNames);
    }

    @Bean
    public io.agentmanager.framework.sandbox.opensandbox.SandboxRenewalRegistry sandboxRenewalRegistry(
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore> storeProvider,
        io.agentmanager.framework.service.SandboxRuntime sandboxRuntime,
        org.springframework.beans.factory.ObjectProvider<SandboxLifecycleConfig> lifecycleConfigProvider,
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.sandbox.opensandbox.SandboxHoldSignal> holdSignalProvider
    ) {
        var store = storeProvider.getIfAvailable();
        var lifecycle = lifecycleConfig(lifecycleConfigProvider);
        if (store == null || !sandboxRuntime.enabled() || !lifecycle.enabled()) {
            return null;
        }
        // 事件汇初值 null，Manager bean 建好后桥接（emit→Manager 环形缓冲统一落事件）；
        // daemon 守护线程在此启动（JVM 退出自然终止；sweep 异常自捕获不影响主流程）
        var registry = new io.agentmanager.framework.sandbox.opensandbox.SandboxRenewalRegistry(
            store, lifecycle.renewIntervalSeconds(), lifecycle.confirmHoldMinutes(), null,
            java.time.Clock.systemUTC(), () -> holdSignalProvider.orderedStream().toList());
        registry.start();
        return registry;
    }

    @Bean
    public io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager sandboxLifecycleManager(
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore> storeProvider,
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.sandbox.opensandbox.SandboxRenewalRegistry> registryProvider,
        SandboxConfig config,
        org.springframework.beans.factory.ObjectProvider<SandboxLifecycleConfig> lifecycleConfigProvider,
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.service.TurnLeaseStore> turnLeaseStoreProvider,
        org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.service.ConfirmContextStore> confirmContextStoreProvider,
        io.agentmanager.framework.service.SandboxRuntime sandboxRuntime
    ) {
        var store = storeProvider.getIfAvailable();
        var registry = registryProvider.getIfAvailable();
        var lifecycle = lifecycleConfig(lifecycleConfigProvider);
        if (store == null || registry == null || !sandboxRuntime.enabled() || !lifecycle.enabled()) {
            return null;
        }
        var manager = new io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager(
            store, registry, lifecycle, config.timeoutMinutes(),
            turnLeaseStoreProvider.getIfAvailable(), confirmContextStoreProvider.getIfAvailable());
        registry.setEventSink(manager::recordLifecycleEvent);
        return manager;
    }

    /** 生命周期配置取值（独立 properties bean；无 provider/bean 时回落默认构造，与 §4.7 默认一致） */
    private static io.agentmanager.framework.config.SandboxLifecycleConfig lifecycleConfig(
        org.springframework.beans.factory.ObjectProvider<SandboxLifecycleConfig> provider) {
        var cfg = provider != null ? provider.getIfAvailable() : null;
        return cfg != null ? cfg
            : new io.agentmanager.framework.config.SandboxLifecycleConfig(true, "", 5, 60, 20, 2, 1000, false);
    }

    /**
     * §4.7 启动校验（U3）：{@code TTL_MINUTES ≥ 1}（上游 create timeout 下限 60s）与
     * {@code RENEW_INTERVAL < TTL×60/2}（续期间隔必须显著小于 TTL，一半即失效）——
     * 违规 fail-fast，不接受静默生效。public 供 U3 单测直调。
     */
    public static void validateLifecycle(SandboxConfig config, SandboxLifecycleConfig lifecycle) {
        if (config.timeoutMinutes() < 1) {
            throw new IllegalStateException("SANDBOX_TIMEOUT_MINUTES must be >= 1 (upstream create timeout lower "
                + "bound is 60s), got " + config.timeoutMinutes());
        }
        if (lifecycle.renewIntervalSeconds() * 2 >= config.timeoutMinutes() * 60L) {
            throw new IllegalStateException("SANDBOX_RENEW_INTERVAL_SECONDS must be < SANDBOX_TIMEOUT_MINUTES*60/2 "
                + "(renew interval must be well under TTL), got interval=" + lifecycle.renewIntervalSeconds()
                + "s ttl=" + config.timeoutMinutes() + "min");
        }
    }

    /**
     * 沙箱回写服务：依赖 WorkspaceReader（而非裸 BaseStore），保证回写命名空间与读取侧一致
     * ——{@code agents/{agent}/users/{uid}}（运行时文件）与
     * {@code agents/{agent}/users/{uid}/skills}（用户技能 L4，key={@code /{技能名}/{路径}}）。
     * 快照差分开关（SANDBOX_SYNC_SNAPSHOT_DIFF，默认 true）与包内基线跳过
     * （SANDBOX_SYNC_SKIP_PACKAGE_BASELINE，默认 true，P1-5：L4 只存用户真实覆盖，不复制
     * 包内基线副本）经 SandboxRuntime 传入；基线目录取 SkillManageService（L2，/config/skills）。
     */
    @Bean
    public WorkspaceSyncService workspaceSyncService(
            io.agentmanager.framework.service.WorkspaceReader workspaceReader,
            io.agentmanager.framework.service.SandboxRuntime sandboxRuntime,
            io.agentmanager.framework.service.SkillManageService skillManageService) {
        return new WorkspaceSyncService(workspaceReader, sandboxRuntime.syncSnapshotDiffEnabled(),
            skillManageService.getSkillsDir(), sandboxRuntime.syncSkipPackageBaselineEnabled());
    }

    /**
     * 工作区读写器：注入 agentName 以对齐框架 RemoteFilesystemSpec(USER) 的 KV 命名空间
     * （{@code agents/{agentName}/users/{userId}/...}）——否则本类写入与框架读取落在不同命名空间，
     * 导致 present_file 读不到 write_file 的结果（e2e-ci-plan §11.3 D3 第二处断裂）。
     *
     * <p>显式建 Bean（而非 @Service 组件扫描），以保证 agentName 一定来自 OAF 配置。
     */
    @Bean
    public io.agentmanager.framework.service.WorkspaceReader workspaceReader(
            DistributedStore distributedStore, OafConfig oafConfig, AgentManagerProperties props,
            org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.service.VikingMemoryClient> vikingClientProvider) {
        var harness = props.harness() != null ? props.harness() : AgentManagerProperties.HarnessConfig.defaults();
        // 记忆总开关传入 WorkspaceReader：false 时运行时文件读取返回空集，
        // 沙箱注入链路（OpenSandbox.injectRuntimeFilesIfNeeded）拿空文件集后天然 no-op。
        // provider=openviking（VikingMemoryClient bean 在位）时同样关闭：记忆供给已由
        // OpenViking 全链路接管，本地 MEMORY.md/memory/ 注入与回写必须关闸，
        // 否则双记忆源并存（issue #419 B-07b；回写侧经 WorkspaceSyncService 同一开关）
        var localMemoryEnabled = harness.memoryEnabled() && vikingClientProvider.getIfAvailable() == null;
        return new io.agentmanager.framework.service.WorkspaceReader(distributedStore, oafConfig.name(),
            localMemoryEnabled);
    }

    @Bean
    public OafConfig oafConfig(
            OafConfigLoader loader,
            org.springframework.beans.factory.ObjectProvider<S3SkillSyncService> s3SkillSyncServiceProvider) {
        s3SkillSyncServiceProvider.ifAvailable(S3SkillSyncService::syncOnStartup);
        var config = loader.load();
        log.info("Loaded OAF: {} v{}", config.name(), config.version());
        log.info("  Skills: {} - {}", config.skills().size(),
            config.skills().stream().map(OafConfig.SkillConfig::name).toList());
        log.info("  MCP: {} - {}", config.mcpServers().size(),
            config.mcpServers().stream().map(OafConfig.McpServerConfig::server).toList());
        log.info("  Tools: {}", config.tools());
        return config;
    }

    /**
     * OAF 配置动态门面：启动时以初始 {@code OafConfig} 初始化；
     * reload（OafReloadService）成功后原子替换为重新解析的实例。
     * 需要感知配置更新的读取点注入本 holder。
     */
    @Bean
    public OafConfigHolder oafConfigHolder(OafConfig oafConfig) {
        return new OafConfigHolder(oafConfig);
    }

    @Bean
    public McpManager mcpManager(AgentManagerProperties props, McpToolRegistrar mcpToolRegistrar) {
        return new McpManager(Path.of(props.configDir()), mcpToolRegistrar);
    }

    @Bean
    public List<Map<String, Object>> mcpConfigs(McpManager mcpManager, OafConfig oafConfig) {
        return mcpManager.loadConfigs(oafConfig.mcpServers());
    }

    @Bean
    public A2uiService a2uiService(OafConfig oafConfig) {
        return new A2uiService(oafConfig.getCatalogId());
    }

    @Bean
    public LLMLogger llmLogger() {
        return new LLMLogger();
    }

    @Bean
    public DataSource dataSource(AgentManagerProperties props) {
        var cp = props.checkpoint();
        var pool = props.harness() != null ? props.harness() : AgentManagerProperties.HarnessConfig.defaults();
        var ds = new HikariDataSource();
        var normalizedUrl = ensureUtcJdbcUrl(cp.jdbcUrl());
        ds.setJdbcUrl(normalizedUrl);
        if (normalizedUrl != null && normalizedUrl.startsWith("jdbc:mysql:")) {
            ds.setConnectionInitSql("SET time_zone = '+00:00'");
        }
        ds.setUsername(cp.username());
        ds.setPassword(cp.password());
        ds.setMaximumPoolSize(pool.dbPoolMaxSize());
        ds.setMinimumIdle(pool.dbPoolMinIdle());
        ds.setConnectionTimeout(pool.dbPoolConnectionTimeoutMs());
        ds.setIdleTimeout(pool.dbPoolIdleTimeoutMs());
        ds.setMaxLifetime(pool.dbPoolMaxLifetimeMs());
        return ds;
    }

    @Bean
    public DbTableNames dbTableNames(AgentManagerProperties props) {
        var cp = props != null ? props.checkpoint() : null;
        return DbTableNames.of(cp != null ? cp.tablePrefix() : "");
    }

    @Bean
    public org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer flywayTablePrefixCustomizer(
            DbTableNames tableNames) {
        return configuration -> {
            configuration.placeholders(java.util.Map.of("table_prefix", tableNames.prefix()));
            if (tableNames.isPrefixed()) {
                configuration.table(tableNames.flywaySchemaHistory());
                configuration.locations("classpath:db/migration-prefixed", "classpath:db/migration-common");
                configuration.baselineOnMigrate(true);
                configuration.baselineVersion("0");
            } else {
                configuration.locations("classpath:db/migration", "classpath:db/migration-common");
            }
        };
    }

    static String ensureUtcJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:mysql:")) {
            return jdbcUrl;
        }
        int q = jdbcUrl.indexOf('?');
        String base = q >= 0 ? jdbcUrl.substring(0, q) : jdbcUrl;
        String query = q >= 0 ? jdbcUrl.substring(q + 1) : "";
        var params = new java.util.LinkedHashMap<String, String>();
        if (!query.isBlank()) {
            for (var part : query.split("&")) {
                if (part.isBlank()) {
                    continue;
                }
                int eq = part.indexOf('=');
                String k = eq >= 0 ? part.substring(0, eq) : part;
                String v = eq >= 0 ? part.substring(eq + 1) : "";
                if ("serverTimezone".equalsIgnoreCase(k)
                        || "connectionTimeZone".equalsIgnoreCase(k)
                        || "forceConnectionTimeZoneToSession".equalsIgnoreCase(k)) {
                    continue;
                }
                params.put(k, v);
            }
        }
        params.put("connectionTimeZone", "UTC");
        params.put("forceConnectionTimeZoneToSession", "true");
        var sb = new StringBuilder(base).append('?');
        boolean first = true;
        for (var entry : params.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(entry.getKey());
            if (!entry.getValue().isEmpty()) {
                sb.append('=').append(entry.getValue());
            }
        }
        return sb.toString();
    }

    /**
     * Redis 连接门面（session_event 事件流存储，见 docs/api-frontend-sse.md §12）。
     * 按 {@code agent.redis.mode} 分流 standalone / cluster 客户端，统一收拢
     * ClientOptions、惰性连接 + 建连退避、key 前缀与首连自检调度（原 redisClient bean
     * 职责的超集，迁移见 docs/redis-cluster-prefix-design.md）。
     *
     * <p><b>这里只建客户端，不建连接。</b>Lettuce 是懒连接的，所以 Redis 不可达**不会**让启动失败；
     * 真正的连接（以及随之而来的启动自检）发生在首次使用时。这是刻意的：
     * Redis 的一次滚动重启不能变成整个 agent 集群的崩溃循环。
     *
     * <p>与「不可达」相对的是「配置错」：URL 非法时 {@code RedisURI.create} 抛
     * {@link IllegalArgumentException}，bean 创建失败 → 启动失败。那属于打包/发布错误，
     * 早失败早发现，两者必须区别对待。
     */
    @Bean(destroyMethod = "close")
    public io.agentmanager.framework.redis.RedisConnectionFacade redisConnectionFacade(
            AgentRedisProperties redis) {
        var facade = io.agentmanager.framework.redis.RedisConnectionFacade.create(redis);
        // 首连预热（first-llm-latency P0）：facade 惰性建连——不预热时首次建连（lettuce 握手 +
        // 首连钩子，实测 ≈0.8s）落在首个会话的 session-agent 创建路径上，计入首推理前延迟。
        // 后台线程提前建连，不阻塞启动；失败静默（惰性重试语义不变）
        Thread.ofPlatform().name("redis-warmup").daemon(true).start(() -> {
            try {
                facade.sync().ping();
            } catch (Exception e) {
                // 预热失败不影响启动：首用时惰性建连（含退避）语义不变
            }
        });
        return facade;
    }

    /**
     * 分布式存储：agent_state 表 (AgentState) + agent_fs 表 (工作区文件)。
     * 使用自定义库名/表名与现有基础设施保持一致。
     *
     * <p><b>@DependsOn("flywayInitializer") 不可省</b>：SDK store 构造期就会建
     * agent_state/agent_fs（CREATE IF NOT EXISTS），若抢在 Flyway 迁移之前执行，全新库上
     * Flyway 会因 schema 非空走 baseline-on-migrate 路径直接基线收场——V1..V5 全部跳过，
     * session_user/turn_lease 等表缺失，对话链路静默瘫痪（2026-09-28 CI E2E 四 job 全红根因）。
     */
    /**
     * OpenViking 记忆客户端（openviking-memory-integration-design；provider!=openviking
     * 或配置不完整返回 null——NullBean，注入点 ObjectProvider 落空，记忆供给按 local 处理）。
     */
    @Bean
    public io.agentmanager.framework.service.VikingMemoryClient vikingMemoryClient(
            org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.config.VikingConfig> cfgProvider) {
        var cfg = cfgProvider.getIfAvailable();
        if (cfg == null || !cfg.enabled()) {
            log.info("OpenViking memory supply disabled (provider={} url/account/keys configured={})",
                cfg == null ? "unset" : cfg.memoryProvider(), cfg != null && cfg.enabled());
            return null;
        }
        log.info("OpenViking memory supply enabled (account={}, sessionCommit={}, mcpSharedContext={})",
            cfg.account(), cfg.sessionCommit(), cfg.mcpSharedContext());
        return new io.agentmanager.framework.service.VikingMemoryClient(cfg);
    }

    /**
     * VikingSessionCommitStateStore 装配门控（issue #418 B-05c）：OpenViking 客户端在位 +
     * OVK_SESSION_COMMIT 开启 + AGENT_MEMORY_ENABLED 开启三者齐备才装配会话归档层——
     * 记忆总开关关闭时不得绕过（与 HarnessAgentFactory 的 memoryEnabled 判定同源语义）。
     */
    static boolean vikingSessionCommitEnabled(io.agentmanager.framework.service.VikingMemoryClient vikingClient,
            io.agentmanager.framework.config.VikingConfig vikingCfg,
            AgentManagerProperties.HarnessConfig harness) {
        return vikingClient != null && vikingCfg != null && vikingCfg.sessionCommit()
            && harness != null && harness.memoryEnabled();
    }

    @Bean
    @org.springframework.context.annotation.DependsOn("flywayInitializer")
    public DistributedStore distributedStore(DataSource dataSource, AgentManagerProperties props,
            DbTableNames tableNames,
            io.agentmanager.framework.service.SessionUserStore sessionUserStore,
            io.agentmanager.framework.service.SessionMessageStore sessionMessageStore,
            io.agentmanager.framework.config.HistoryConfig historyConfig,
            org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.service.VikingMemoryClient> vikingClientProvider,
            org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.config.VikingConfig> vikingCfgProvider,
            org.springframework.beans.factory.ObjectProvider<io.agentmanager.framework.config.StageProgressConfig> stageProgressCfgProvider) {
        var dbName = props.checkpoint().resolvedDbName();
        var harness = props.harness() != null ? props.harness() : AgentManagerProperties.HarnessConfig.defaults();
        // AgentStateStore 装饰链（自内向外，顺序不可换）：
        //   ① MysqlAgentStateStore —— 真实 MySQL 存储（官方校验仅拒空/超长，
        //      沙箱 slot ID sandbox/user/{agentId}/{userId} 含 / 天然放行）
        //   ② VikingSessionCommitStateStore —— OpenViking 会话归档 append（OVK_SESSION_COMMIT，
        //      openviking-memory-integration-design §11.1；不启用则不存在此层）
        //   ③ SessionMessageArchiveStateStore —— 会话消息轨 write-through 归档（压缩后历史可查，
        //      docs/session-history-archive-design.md）；须在 Backfill 之内才拿得到回填后形态
        //   ④ AskingContentBackfillStateStore —— 持久化前把 ASKING tool_use 块 content 回填为
        //      input 的 JSON 字符串——修复 HITL 恢复时 ToolValidator 抛 'argument "content" is null'
        io.agentscope.core.state.AgentStateStore agentStateStore =
            new io.agentscope.extensions.mysql.state.MysqlAgentStateStore(
                dataSource, dbName, tableNames.agentState(), true);
        var vikingCfg = vikingCfgProvider.getIfAvailable();
        var vikingClient = vikingClientProvider.getIfAvailable();
        if (vikingSessionCommitEnabled(vikingClient, vikingCfg, harness)) {
            var stageProgressCfg = stageProgressCfgProvider.getIfAvailable();
            agentStateStore = new io.agentmanager.framework.service.VikingSessionCommitStateStore(
                agentStateStore, vikingClient,
                sessionUserStore,
                stageProgressCfg == null || stageProgressCfg.enabled());
        }
        if (historyConfig == null || historyConfig.archiveEnabled()) {
            agentStateStore = new io.agentmanager.framework.service.SessionMessageArchiveStateStore(
                agentStateStore, sessionMessageStore);
        }
        var store = DistributedStore.builder()
            .agentStateStore(new io.agentmanager.framework.sandbox.opensandbox.AskingContentBackfillStateStore(
                agentStateStore))
            .baseStore(JdbcStore.builder(dataSource)
                .tableName(tableNames.agentFs())
                .initializeSchema(true)
                .build())
            .build();
        log.info("DistributedStore initialized ({} . agent_state + agent_fs, historyArchive={}, vikingSessionCommit={})",
            dbName, historyConfig == null || historyConfig.archiveEnabled(),
            vikingSessionCommitEnabled(vikingClient, vikingCfg, harness));
        return store;
    }

    /**
     * agent_state 装饰链的关停回调（issue #496）：DistributedStore 本身无 close，Spring
     * inferred destroyMethod 无生效目标，VikingSessionCommitStateStore 的 worker 排空
     * （close → delegate.close() 逐层透传至 MysqlAgentStateStore）在关停时不会被触发。
     */
    @Bean
    public org.springframework.beans.factory.DisposableBean agentStateStoreShutdownHook(
            DistributedStore distributedStore) {
        return () -> distributedStore.agentStateStore().close();
    }

    @Bean
    public io.agentmanager.framework.tool.BusinessTools businessTools() {
        return new io.agentmanager.framework.tool.BusinessTools();
    }

    /**
     * 沙箱状态读取（PUT /sandbox/env 定位容器用，docs/sandbox-env-update-design.md §5.1）：
     * 与 HarnessAgent 内部同源——同一 AgentStateStore + 同一 agentId（OafConfig.name()），
     * 保证按同一槽位键读到 harness 持久化的 SandboxState。
     */
    @Bean
    public io.agentscope.harness.agent.sandbox.SessionSandboxStateStore sessionSandboxStateStore(
            DistributedStore distributedStore, OafConfig oafConfig) {
        return new io.agentscope.harness.agent.sandbox.SessionSandboxStateStore(
            distributedStore.agentStateStore(), oafConfig.name());
    }

    @Bean
    public io.agentmanager.framework.tool.FileTools fileTools(
        io.agentmanager.framework.service.FileAssetStore fileAssetStore,
        io.agentmanager.framework.service.storage.FileStorage fileStorage,
        io.agentmanager.framework.config.AgentManagerProperties props,
        io.agentmanager.framework.service.SandboxRuntime sandboxRuntime,
        io.agentmanager.framework.service.WorkspaceReader workspaceReader,
        SessionUserStore sessionUserStore,
        OafConfig oafConfig
    ) {
        // 规范键解析（issue #52）：present_file 沙箱归属校验须与 SandboxUserKeyMiddleware
        // 同源反查真实用户，否则 Channel 链路 ctx.userId（网关 peer）与沙箱绑定键不等 → 直读被误拒
        var sessionKeyResolver = new SessionKeyResolver(sessionUserStore, oafConfig.slug());
        // 沙箱部署注册无 file_content_base64 参数的形态：base64 回退要求 LLM 在 tool call
        // 参数里复述文件全文，大文件必超输出上限被截断 → 工具报错 → file_ready 静默丢失
        if (sandboxRuntime.enabled()) {
            return new io.agentmanager.framework.tool.FileTools.SandboxAwareFileTools(
                fileAssetStore, fileStorage, props, sandboxRuntime, workspaceReader, sessionKeyResolver);
        }
        return new io.agentmanager.framework.tool.FileTools(fileAssetStore, fileStorage, props,
            sandboxRuntime, workspaceReader, sessionKeyResolver);
    }

    /**
     * 内置工具运行时注册表（issue #28）：/tools includeInternal 中 CustomTool 段的事实源。
     * 与 customTools 同源（同一批 @Tool bean），deniedTools 类粒度剔除语义与 harnessAgent
     * 装配一致；经 OafConfigHolder 每请求取值，OAF reload（deniedTools 变更）即时反映。
     * SDK（Harness 框架）自注册的内置工具不在此列——经
     * {@link io.agentmanager.framework.service.InternalToolRegistry#listSdkInternalTools}
     * 从运行中 agent 的 Toolkit 实际注册集透出（issue #39 拆字段口径）。
     */
    @Bean
    public io.agentmanager.framework.service.InternalToolRegistry internalToolRegistry(
        OafConfigHolder oafConfigHolder,
        List<io.agentmanager.framework.tool.CustomTool> customTools
    ) {
        return new io.agentmanager.framework.service.InternalToolRegistry(oafConfigHolder, customTools);
    }

    /** 按 LLM 配置构建 ChatModel（装配逻辑见 {@link ChatModelFactory}，托管/系统模型共用同一口径） */
    io.agentscope.extensions.model.openai.OpenAIChatModel buildChatModel(
        AgentManagerProperties.LLMConfig llm,
        AgentManagerProperties.HarnessConfig harness) {
        return ChatModelFactory.build(llm, harness);
    }

    /**
     * 会话标题生成专用模型：与主对话模型同配置的独立实例（**系统模型**，LLM_* 环境变量），
     * 供 {@link io.agentmanager.framework.service.SessionTitleService} 在会话首条消息后异步生成标题。
     * 不参与 HarnessAgent 装配（独立实例，避免影响主链路追踪/日志包装）；
     * 叠加 TracingModelWrapper：标题调用绕过 middleware 链，补 OTel span（title）。
     */
    @Bean
    public io.agentscope.core.model.Model titleGenerationModel(AgentManagerProperties props) {
        var llm = props.llm();
        var harness = props.harness() != null ? props.harness() : AgentManagerProperties.HarnessConfig.defaults();
        return new io.agentmanager.framework.service.TracingModelWrapper(
            ChatModelFactory.build(llm, harness), "title");
    }

    /**
     * HarnessAgent 单例：构建逻辑在 {@link HarnessAgentFactory}（启动与 reload 共用同一装配代码）。
     * reload 时 OafReloadService 调 factory.build(...) 重建并经 AgentRuntimeService/A2A
     * 的 holder 原子切换引用，本 Bean 引用保持启动实例不变。
     */
    @Bean
    public HarnessAgent harnessAgent(
        AgentManagerProperties props,
        HarnessAgentFactory harnessAgentFactory,
        DistributedStore distributedStore,
        OafConfig oafConfig,
        LLMLogger llmLogger,
        UiContextStore uiContextStore,
        SessionUserStore sessionUserStore,
        io.agentmanager.framework.service.ModelCatalog modelCatalog,
        @Autowired(required = false) OpenSandboxFilesystemSpec sandboxSpec
    ) {
        return harnessAgentFactory.build(oafConfig, distributedStore, llmLogger,
            uiContextStore, sessionUserStore, modelCatalog, sandboxSpec);
    }

    /**
     * 会话标题生成服务：装配 master 版实现（@Qualifier("titleGenerationModel") 注入 + 并发去重 + 空结果回退）。
     * 标题固定使用系统模型，不受会话级模型切换影响。
     */
    @Bean
    public io.agentmanager.framework.service.SessionTitleService sessionTitleService(
            io.agentscope.core.model.Model titleGenerationModel,
            SessionUserStore sessionUserStore) {
        return new io.agentmanager.framework.service.SessionTitleService(
            titleGenerationModel, sessionUserStore);
    }

    @Bean
    public io.agentmanager.framework.service.ConfirmContextStore confirmContextStore(DataSource dataSource,
            AgentManagerProperties props, DbTableNames tableNames) {
        var cleanup = props.cleanup();
        var ttl = cleanup != null ? cleanup.confirmTtlMinutes() : 30;
        return new io.agentmanager.framework.service.ConfirmContextStore(dataSource,
            java.time.Duration.ofMinutes(ttl),
            tableNames);
    }

    @Bean
    public io.agentmanager.framework.service.TurnLeaseStore turnLeaseStore(DataSource dataSource,
            AgentManagerProperties props, DbTableNames tableNames) {
        var cleanup = props.cleanup();
        var ttl = cleanup != null ? cleanup.turnLeaseTtlSeconds() : 60;
        var renew = cleanup != null ? cleanup.turnLeaseRenewSeconds() : 20;
        return new io.agentmanager.framework.service.TurnLeaseStore(dataSource,
            java.time.Duration.ofSeconds(ttl),
            java.time.Duration.ofSeconds(renew),
            tableNames);
    }

    @Bean
    public io.agentmanager.framework.service.ToolAuditStore toolAuditStore(DataSource dataSource,
            AgentManagerProperties props, DbTableNames tableNames) {
        var cleanup = props.cleanup();
        var retention = cleanup != null ? cleanup.auditRetentionDays() : 30;
        return new io.agentmanager.framework.service.ToolAuditStore(dataSource, retention, tableNames);
    }

    @Bean
    public io.agentmanager.framework.guard.GuardJudgeLogStore guardJudgeLogStore(DataSource dataSource,
            @Autowired(required = false) GuardConfig guardConfig, DbTableNames tableNames) {
        int retention = guardConfig != null ? guardConfig.effectiveMissingTool().logRetentionDays() : 14;
        return new io.agentmanager.framework.guard.GuardJudgeLogStore(dataSource, retention, tableNames);
    }

    @Bean
    public io.agentmanager.framework.service.SessionContextStore sessionContextStore(DataSource dataSource,
            io.agentmanager.framework.config.SessionContextConfig sessionContextConfig,
            DbTableNames tableNames) {
        return new io.agentmanager.framework.service.SessionContextStore(dataSource,
            sessionContextConfig.maxTotalChars(), tableNames);
    }

    /**
     * session_event 的 Redis Streams 存储层（只有它需要真 Redis）。
     * 惰性连接：这里不建连，所以 Redis 不可达不会影响启动。
     * 连接管理（建客户端/惰性建连/退避/自检调度）已收拢到 {@link RedisConnectionFacade}。
     */
    @Bean
    public io.agentmanager.framework.service.RedisEventLog redisEventLog(
            io.agentmanager.framework.redis.RedisConnectionFacade redisConnectionFacade,
            AgentRedisProperties redis) {
        return new io.agentmanager.framework.service.RedisEventLog(redisConnectionFacade, redis);
    }

    @Bean
    public io.agentmanager.framework.service.SessionEventStore sessionEventStore(
            io.agentmanager.framework.service.RedisEventLog redisEventLog,
            AgentManagerProperties props) {
        var cleanup = props.cleanup();
        // 同一份 7 天：这里算 TTL，不再有第二个来源（旧的 deleteBefore 已随 TTL 一并下线）
        var retention = cleanup != null && cleanup.sessionRetentionDays() > 0 ? cleanup.sessionRetentionDays() : 30;
        return new io.agentmanager.framework.service.SessionEventStore(redisEventLog, retention);
    }

    @Bean
    public io.agentmanager.framework.service.SessionEventBus sessionEventBus(
            io.agentmanager.framework.service.SessionEventStore sessionEventStore,
            AgentManagerProperties props) {
        var sse = props.sse();
        var heartbeat = sse != null ? java.time.Duration.ofSeconds(sse.heartbeatSeconds()) : java.time.Duration.ofSeconds(20);
        var eviction = sse != null ? java.time.Duration.ofMinutes(sse.sinksEvictionMinutes()) : java.time.Duration.ofMinutes(5);
        var bufSize = sse != null ? sse.sinksBufferSize() : 256;
        return new io.agentmanager.framework.service.SessionEventBus(sessionEventStore, heartbeat, eviction, bufSize);
    }

    /**
     * 会话事件追赶器（durable-sse-multinode-plan §2.4）：观察者路径的实现，
     * 只读 Pod 间共享的存储（session_event 在 Redis；turn_lease / confirm_context 仍在 MySQL），
     * 用于被订阅的 session 执行在另一副本上的场景。轮询间隔由
     * AGENT_SSE_TAIL_POLL_MS 控制（默认 300ms）。
     */
    @Bean
    public io.agentmanager.framework.service.SessionEventTailer sessionEventTailer(
            io.agentmanager.framework.service.SessionEventStore sessionEventStore,
            io.agentmanager.framework.service.TurnLeaseStore turnLeaseStore,
            io.agentmanager.framework.service.AgentRuntimeService agentRuntimeService,
            io.agentmanager.framework.service.TurnIntentStore turnIntentStore,
            AgentManagerProperties props) {
        var sse = props.sse();
        var poll = sse != null ? java.time.Duration.ofMillis(sse.tailPollMs())
                               : java.time.Duration.ofMillis(300);
        // 与 EventBus 共用 heartbeatSeconds：两条路径面对的入口代理超时是同一个
        var heartbeat = sse != null ? java.time.Duration.ofSeconds(sse.heartbeatSeconds())
                                    : java.time.Duration.ofSeconds(20);
        return new io.agentmanager.framework.service.SessionEventTailer(
            sessionEventStore, turnLeaseStore, agentRuntimeService, poll, heartbeat, turnIntentStore);
    }

    @Bean
    public AgentRuntimeService agentRuntimeService(
        OafConfig oafConfig,
        OafConfigHolder oafConfigHolder,
        HarnessAgent harnessAgent,
        List<Map<String, Object>> mcpConfigs,
        LLMLogger llmLogger,
        io.agentmanager.framework.service.ConfirmContextStore confirmContextStore,
        io.agentmanager.framework.service.AgentStateReader agentStateReader,
        org.springframework.beans.factory.ObjectProvider<SandboxRuntime> sandboxRuntimeProvider,
        HarnessAgentFactory harnessAgentFactory,
        DistributedStore distributedStore,
        UiContextStore uiContextStore,
        SessionUserStore sessionUserStore,
        io.agentmanager.framework.service.ModelCatalog modelCatalog,
        org.springframework.beans.factory.ObjectProvider<OpenSandboxFilesystemSpec> sandboxSpecProvider
    ) {
        var sandboxRuntime = sandboxRuntimeProvider.getIfAvailable();
        boolean isolation = sandboxRuntime != null && sandboxRuntime.sessionAgentIsolationEnabled();
        var service = isolation
            ? new AgentRuntimeService(oafConfig, harnessAgent, mcpConfigs, llmLogger, confirmContextStore,
                true, sandboxRuntime.sessionAgentCacheMax(), sandboxRuntime.sessionAgentCacheTtlMinutes())
            : new AgentRuntimeService(oafConfig, harnessAgent, mcpConfigs, llmLogger, confirmContextStore);
        // HITL 恢复优先走 AgentState（无 TTL）：官方 SDK 把 ASKING 工具连同 replyId 持久化在 state 里
        service.setAgentStateReader(agentStateReader);
        if (isolation) {
            // 会话级工厂与 OafReloadService 的 B 路径同参（build 入参完全一致）；
            // reload 时 OafReloadService 会更新此工厂并清缓存（世代失效）
            service.setSessionAgentFactory(() -> harnessAgentFactory.build(oafConfigHolder.get(),
                distributedStore, llmLogger, uiContextStore, sessionUserStore, modelCatalog,
                sandboxSpecProvider.getIfAvailable()));
            log.info("Per-session agent isolation enabled (cacheMax={}, ttlMinutes={}m)",
                sandboxRuntime.sessionAgentCacheMax(), sandboxRuntime.sessionAgentCacheTtlMinutes());
        }
        return service;
    }

    static void validateFallbackConfig(SandboxConfig config) {
        String mode = config.skillsFallbackMode();
        String trimmedMode = mode == null ? "" : mode.trim();
        if (!trimmedMode.isEmpty()
                && !io.agentmanager.framework.sandbox.opensandbox.OpenSandboxClientOptions.SKILLS_FALLBACK_MODE_PUSH
                    .equalsIgnoreCase(trimmedMode)
                && !io.agentmanager.framework.sandbox.opensandbox.OpenSandboxClientOptions.SKILLS_FALLBACK_MODE_OFF
                    .equalsIgnoreCase(trimmedMode)) {
            log.warn("Invalid SANDBOX_SKILLS_FALLBACK_MODE='{}' (expected 'push' or 'off'); fallback push is disabled",
                mode);
            return;
        }
        if (io.agentmanager.framework.sandbox.opensandbox.OpenSandboxClientOptions.skillsFallbackPushEnabled(mode)) {
            String fbDir = config.skillsFallbackStoreDir();
            if (!io.agentmanager.framework.sandbox.opensandbox.OpenSandboxClientOptions.isValidFallbackStoreDir(fbDir)) {
                log.warn("Invalid SANDBOX_SKILLS_FALLBACK_STORE_DIR='{}'; fallback push will fail until fixed",
                    fbDir);
                return;
            }
            String primary = config.skillsSharedStore() == null ? "" : config.skillsSharedStore().trim();
            if (io.agentmanager.framework.sandbox.opensandbox.OpenSandboxClientOptions
                    .fallbackStoreCollidesWithPrimary(fbDir, primary)) {
                log.warn("SANDBOX_SKILLS_FALLBACK_STORE_DIR='{}' collides with SANDBOX_SKILLS_SHARED_STORE='{}'",
                    fbDir, primary);
            }
        }
    }
}
