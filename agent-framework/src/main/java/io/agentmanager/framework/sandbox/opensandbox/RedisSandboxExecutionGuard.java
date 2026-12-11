package io.agentmanager.framework.sandbox.opensandbox;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentscope.harness.agent.sandbox.SandboxExecutionGuard;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentmanager.framework.redis.RedisConnectionFacade;
import io.agentmanager.framework.service.SessionKeyNamespace;
import io.agentmanager.framework.service.SessionUserStore;
import io.lettuce.core.RedisException;
import io.lettuce.core.SetArgs;
import io.lettuce.core.ScriptOutputType;

/**
 * 基于 Redis 的沙箱并发执行守卫（issue #27：官方文档 §9 对 USER 隔离范围的明确要求）。
 *
 * <p><b>背景</b>：框架装配 {@code IsolationScope.USER}（同用户跨会话共享沙箱 state slot），
 * harness 官方文档明确"USER 范围是顺序复用而非并发共享，多副本/并发场景建议配置
 * {@code SandboxExecutionGuard} 串行化共享 slot"。未配置时同用户并发 agent call 会在
 * harness 侧并发 hydrate 同一容器（固定临时路径互踩）与并发创建容器（端口分配竞态）——
 * 即 #27 观测到的两类故障。
 *
 * <p><b>锁键翻译（2026-10-16）</b>：官方语义要求"锁粒度 = slot 共享粒度 = 真实用户"。
 * 但 Channel 链路（/threads/chat 经 ChatUiChannel 网关）下 SDK 会改写 RuntimeContext——
 * ctx.userId 是网关 peer（=前端 sessionId，见 SessionKeyResolver javadoc），直接用它组键
 * 会让锁退化为"每会话一把"（实测 sbx:guard:user:{sa2-main}/{sb2-sbx} 两锁并存，同用户
 * 两个会话并行复用同一 slot）。本类在组键前经 {@link SessionKeyResolver#realUserId} 反查
 * session_user 表还原真实用户；反查不可用/未命中时回退原值（A2A / invoke 链路 ctx.userId
 * 本就是真实用户，回退保持其行为不变）。用户身份命名空间的值（{@code u-} 前缀 /
 * {@code debug-user}）不是会话键，一律不反查（issue #558：防止抢注行把 A2A 用户解析为攻击者）。
 *
 * <p><b>锁粒度跟随 slot 粒度（2026-10-21）</b>：per-session agent 隔离
 * （{@code SANDBOX_SESSION_AGENT_ISOLATION}）落地后，隔离键值本身就是 slot 粒度——
 * Channel 链路 = 前端 sid（每会话一个 slot/容器），A2A 链路 = 真实用户（每用户一个）。
 * 此时再反查真实用户组键会让同用户多个会话在"各自独立 slot"上互相排队（过度串行，
 * 即用户反馈的同用户两会话无法并发）。{@code sessionGranularLocks=true} 时锁键直接用
 * 隔离键原值（与 slot 严格同粒度，同会话互斥由 turn_lease 裁决）；false（共享单例
 * agent，单槽 FS 仍跨会话互踩）保持反查真实用户的旧行为。
 *
 * <p><b>实现</b>：SET NX PX + Lua 比较删除（与 turn_lease 同款互斥语义）。同一隔离键
 * （USER → 真实用户）串行进入；租约 TTL 为崩溃自愈兜底（进程被杀时锁到期自动释放）。
 *
 * <p><b>fail-open</b>：Redis 不可用时放行并限流告警——守卫是正确性增强，不能反过来
 * 成为对话可用性的单点。官方 noop() 语义即"无锁"。
 */
public class RedisSandboxExecutionGuard implements SandboxExecutionGuard {

    private static final Logger log = LoggerFactory.getLogger(RedisSandboxExecutionGuard.class);

    /** 释放锁的 Lua：仅当持有 token 匹配才删除（防误删他人租约） */
    private static final String RELEASE_LUA =
        "if redis.call('get',KEYS[1])==ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end";

    private static final long RETRY_INTERVAL_MS = 200;

    /** 裸 key 的固定段（实际 key = facade.key(前缀 + scope + value)，前缀由门面统一追加） */
    private static final String GUARD_PREFIX = "sbx:guard";

    /** 反查结果短缓存 TTL：session_user 行在会话生命周期内不变，缓存只为挡自旋重试的查库频率 */
    private static final long LOOKUP_CACHE_TTL_MS = 30_000L;

    /** 反查不到/异常时的负缓存 TTL：避免自旋路径每 200ms 打一次 DB */
    private static final long NEGATIVE_CACHE_TTL_MS = 5_000L;

    private final RedisConnectionFacade facade;
    private final long leaseTtlMs;
    private final SessionUserStore sessionUserStore;
    /**
     * 锁粒度跟随 slot 粒度（per-session agent 隔离开启时为 true）：
     * true = 锁键用隔离键原值（Channel=前端 sid 每会话一把，A2A=真实用户每用户一把）；
     * false = 反查真实用户（共享单例 agent 时代的旧行为，同用户串行保护单槽 FS）。
     */
    private final boolean sessionGranularLocks;

    /** fail-open 限流：上次告警时间戳，60s 内不重复刷屏 */
    private volatile long lastFailOpenWarnAt = 0L;

    /**
     * 生命周期身份注入目标 spec（sandbox-pool-opensandbox-design §4.2 捕获点；null = 未装配，
     * 零行为变化）。仅 lifecycle 开启时由装配处（AgentScopeConfig）注入——guard 关闭即
     * Noop 守卫、注入点消失，装配处对此 fail-fast（评审 d3：SANDBOX_GUARD_ENABLED=true
     * 是生命周期的前置条件）。
     */
    private volatile OpenSandboxFilesystemSpec lifecycleIdentitySpec;

    /** key.value → 解析结果（真实 userId 或 null=回退原值）+ 时间戳。容量有界（活跃会话数），过期条目惰性清理 */
    private final ConcurrentHashMap<String, CachedLookup> lookupCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> userIdCache = new ConcurrentHashMap<>();

    private record CachedLookup(String realUserId, long at, boolean degraded) {}

    /** 反查句柄为 null 时的兼容构造（单测/无 store 部署）：行为与修复前逐字节一致 */
    public RedisSandboxExecutionGuard(RedisConnectionFacade facade, long leaseTtlMs) {
        this(facade, leaseTtlMs, null);
    }

    public RedisSandboxExecutionGuard(RedisConnectionFacade facade, long leaseTtlMs,
                                      SessionUserStore sessionUserStore) {
        this(facade, leaseTtlMs, sessionUserStore, false);
    }

    public RedisSandboxExecutionGuard(RedisConnectionFacade facade, long leaseTtlMs,
                                      SessionUserStore sessionUserStore, boolean sessionGranularLocks) {
        this.facade = facade;
        this.leaseTtlMs = leaseTtlMs;
        this.sessionUserStore = sessionUserStore;
        this.sessionGranularLocks = sessionGranularLocks;
    }

    @Override
    public SandboxLease tryEnter(SandboxIsolationKey key) throws InterruptedException {
        injectLifecycleIdentity(key);
        // 多 Agent 共用 oaf-redis 时 sbx:guard:user:{uid} 会跨服务互锁——agent.redis.prefix
        // 经 facade.key() 统一切分（本类的旧构造器注入 keyPrefix 的职责已并入门面）
        String redisKey = facade.key(GUARD_PREFIX + ":"
            + key.getScope().name().toLowerCase() + ":" + resolveLockValue(key));
        String token = UUID.randomUUID().toString();
        var args = SetArgs.Builder.nx().px(leaseTtlMs);
        while (true) {
            try {
                String resp = commands().set(redisKey, token, args);
                if ("OK".equals(resp)) {
                    return new RedisLease(redisKey, token);
                }
                // 已被同用户其他 call 持有：等待重试（阻塞语义，与官方 Guard 契约一致）
                Thread.sleep(RETRY_INTERVAL_MS);
            } catch (RedisException e) {
                failOpen(redisKey, e);
                return SandboxLease.noop();
            }
        }
    }

    /** 生命周期身份注入目标（仅 lifecycle 开启时由 AgentScopeConfig 装配处调用；null = 未装配） */
    public void setLifecycleIdentitySpec(OpenSandboxFilesystemSpec spec) {
        this.lifecycleIdentitySpec = spec;
    }

    /**
     * 借出身份捕获（sandbox-pool-opensandbox-design §4.2 捕获点，全 fail-soft）：守卫
     * {@code tryEnter} 与 {@code SandboxManager.acquire} 的 create/resume 在<b>同一线程</b>内
     * 直调（acquire 字节码内无线程跳变，PR #276 injectPoolIdentity 同款实证）——此处写
     * {@link OpenSandboxFilesystemSpec} 的请求级 ThreadLocal 是唯一落在正确线程的注入点。
     * 控制器侧注入（http-nio 线程或 create-lambda 订阅线程）会被
     * {@code HarnessGateway.withGatedStream} 的 defer+subscribeOn(boundedElastic) 挪线程失效。
     *
     * <p>写法为<b>无条件覆盖写</b>：boundedElastic worker 复用时残留的 ThreadLocal 值在每次
     * acquire 前被刷新（takePending* 的 remove 语义保证用后即清）。sid 语义：chat 链路
     * key.value=网关 peer（=前端 sid，=turn_lease 键）；A2A/invoke 链路 key.value=真实用户
     * （binding 的 session_id 随之为真实用户，同用户 A2A 任务共享一条绑定——配额按真实用户计数）。
     *
     * <p>任何异常只告警不抛——注入是生命周期增强，守卫锁才是本职，不得反成对话可用性单点。
     */
    private void injectLifecycleIdentity(SandboxIsolationKey key) {
        var spec = lifecycleIdentitySpec;
        if (spec == null || key == null) {
            return;
        }
        try {
            if (key.getScope() != io.agentscope.harness.agent.IsolationScope.USER
                    && key.getScope() != io.agentscope.harness.agent.IsolationScope.SESSION) {
                return;
            }
            String value = key.getValue();
            ResolvedIdentity resolved = resolveUserIdentity(value);
            if (resolved.poisoned()) {
                spec.setPendingSessionId("");
                spec.setPendingUserKey("");
                return;
            }
            if (resolved.transientError()) {
                spec.setPendingSessionId("");
                spec.setPendingUserKey("");
                return;
            }
            spec.setPendingSessionId(value != null ? value : "");
            spec.setPendingUserKey(resolved.userKey());
        } catch (Exception e) {
            log.debug("Lifecycle identity inject skipped (fail-soft): {}", e.getMessage());
        }
    }

    private record ResolvedIdentity(String userKey, boolean poisoned, boolean transientError) {
        boolean degraded() {
            return poisoned || transientError;
        }
    }

    /**
     * 锁键值翻译：USER 范围下 sessionGranularLocks=true 时直接用隔离键原值
     * （与 slot 严格同粒度，跳过反查——自旋路径连 DB 都不打）；否则经 session_user
     * 反查真实用户（Channel 链路 key.value 是网关 peer=前端 sessionId）。
     * SESSION/AGENT/GLOBAL 范围值本就是规范键，原样返回。
     * 反查不可用/未命中回退原值（A2A / invoke 链路行为不变）。结果短缓存挡自旋查库。
     */
    private String resolveLockValue(SandboxIsolationKey key) {
        if (sessionUserStore == null
                || key.getScope() != io.agentscope.harness.agent.IsolationScope.USER) {
            return key.getValue();
        }
        if (sessionGranularLocks) {
            return key.getValue();
        }
        return resolveUserLockValue(key.getValue());
    }

    /** USER 范围的键值翻译（包级可见供单测）：反查命中用真实用户，未命中/异常回退原值 */
    String resolveUserLockValue(String raw) {
        return resolveUserIdentity(raw).userKey();
    }

    private ResolvedIdentity resolveUserIdentity(String raw) {
        if (raw == null || raw.isBlank() || SessionKeyNamespace.isUserIdentity(raw)) {
            return new ResolvedIdentity(raw, false, false);
        }
        long now = System.currentTimeMillis();
        Long cachedUidAt = userIdCache.get(raw);
        if (cachedUidAt != null && now - cachedUidAt < LOOKUP_CACHE_TTL_MS) {
            return new ResolvedIdentity(raw, false, false);
        }
        boolean transientError = false;
        try {
            if (sessionUserStore.existsAsUserIdStrict(raw)) {
                userIdCache.put(raw, now);
                lookupCache.remove(raw);
                if (userIdCache.size() > 1024) {
                    userIdCache.entrySet().removeIf(e -> now - e.getValue() > 2 * LOOKUP_CACHE_TTL_MS);
                }
                return new ResolvedIdentity(raw, false, false);
            }
        } catch (Exception e) {
            transientError = true;
            log.debug("Guard existsAsUserId lookup errored for {}: {}", raw, e.getMessage());
        }
        var cached = lookupCache.get(raw);
        if (cached != null && now - cached.at() < (cached.realUserId() != null
                ? LOOKUP_CACHE_TTL_MS : NEGATIVE_CACHE_TTL_MS)) {
            if (cached.realUserId() != null) {
                return new ResolvedIdentity(cached.realUserId(), false, false);
            }
            return new ResolvedIdentity(raw, cached.degraded(), transientError);
        }
        String real = null;
        try {
            real = sessionUserStore.findUserIdBySessionStrict(raw);
        } catch (Exception e) {
            transientError = true;
            log.debug("Guard lock-value lookup errored for {}: {}", raw, e.getMessage());
        }
        boolean poisoned = "unknown".equalsIgnoreCase(real);
        if (poisoned) {
            real = null;
        }
        if (!transientError || poisoned || (real != null && !real.isBlank())) {
            lookupCache.put(raw, new CachedLookup(real, now, poisoned));
            if (lookupCache.size() > 1024) {
                lookupCache.entrySet().removeIf(e -> now - e.getValue().at() > 2 * LOOKUP_CACHE_TTL_MS);
            }
        }
        return real != null && !real.isBlank()
            ? new ResolvedIdentity(real, false, false)
            : new ResolvedIdentity(raw, poisoned, transientError);
    }

    /**
     * 同步命令视图经门面取（惰性建连 + 建连退避已收拢在门面，与 RedisEventLog 共享一份逻辑）。
     * SET/Lua EVAL 都是单 key 命令，standalone 与 cluster 连接的 sync 视图同源。
     */
    private io.lettuce.core.cluster.api.sync.RedisClusterCommands<String, String> commands() {
        return facade.sync();
    }

    private void failOpen(String redisKey, Exception cause) {
        long now = System.currentTimeMillis();
        if (now - lastFailOpenWarnAt > 60_000L) {
            lastFailOpenWarnAt = now;
            log.warn("SandboxExecutionGuard fail-open（Redis 不可用，沙箱并发防护降级为无锁）: key={}, cause={}",
                    redisKey, cause.getMessage());
        }
    }

    /** 持有句柄：close 时按 token 比较删除；重复 close / TTL 已过均幂等无害 */
    private final class RedisLease implements SandboxLease {
        private final String redisKey;
        private final String token;

        private RedisLease(String redisKey, String token) {
            this.redisKey = redisKey;
            this.token = token;
        }

        @Override
        public void close() {
            try {
                commands().eval(RELEASE_LUA, ScriptOutputType.INTEGER, new String[]{redisKey}, token);
            } catch (RedisException e) {
                // 释放失败无害：TTL 到期自愈，仅记录
                log.info("Sandbox guard lease release failed (TTL will recover): key={}, cause={}",
                        redisKey, e.getMessage());
            }
        }
    }
}
