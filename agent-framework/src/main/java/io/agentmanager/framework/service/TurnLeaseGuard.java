package io.agentmanager.framework.service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentscope.harness.agent.gateway.TurnLease;

/**
 * Turn 租约守卫（无状态单次流架构共用，见 stateless-single-stream-plan 4.1.3 执行权语义）。
 *
 * <p>持有一个已获取的 turn_lease token，并启动后台续租（默认每 20s，TTL 60s）；release 幂等：
 * 停续租 + 删除租约行。
 *
 * <p>续租的三种结果处置不同（见 {@link TurnLeaseStore.RenewOutcome}）：
 * <ul>
 *   <li>{@code HELD} —— 正常，刷新「最近一次确认持有」的时刻</li>
 *   <li>{@code ERROR}（瞬时故障）—— <b>不停止</b>续租，下一拍自动重试；只有持续到
 *       {@link #isLost()} 的判据超时才算丢锁</li>
 *   <li>{@code LOST}（真被接管/释放）—— 立刻判定失去执行权</li>
 * </ul>
 *
 * <p><b>调用方必须在写入前检查 {@link #isLost()}</b>：判定为丢锁意味着本副本已不再拥有该
 * session 的写入权，继续 append 会用与接管者重叠的 seq 区间写事件。
 *
 * <p>语义约束：租约只覆盖活跃执行段，到 turn 收尾（AGENT_END/error 处理）释放；HITL
 * permission_ask 只落确认上下文 + 广播帧，不提前让出锁（ASKING 快照随收尾落库后再放行
 * confirm 恢复）；挂起期间新消息由 chat 入口预检拒绝；confirm-stream 恢复 = 新执行段需
 * 重新 acquire（带超时排队）。
 */
public final class TurnLeaseGuard implements TurnLease {

    private static final Logger log = LoggerFactory.getLogger(TurnLeaseGuard.class);

    private final TurnLeaseStore store;
    private final String sessionId;
    private final String token;
    private enum LifecycleState {
        ACTIVE,
        RELEASING,
        RELEASED,
        LOST_BY_TAKEOVER,
        FORCE_RELEASING
    }

    private final ScheduledExecutorService renewer;
    private final AtomicReference<LifecycleState> lifecycleState = new AtomicReference<>(LifecycleState.ACTIVE);

    private final long lostAfterNanos;

    /** 最近一次确认持有租约的**单调**时刻 */
    private volatile long lastHeldNanos;

    /**
     * 本 guard 的创建时刻（单调）：与 {@link #MAX_LIFETIME_NANOS} 一起构成**硬寿命上限**。
     *
     * <p><b>为什么需要</b>（e2e 实测，D7 线程泄漏）：SSE 订阅取消后若 SDK 侧不再推进
     * turn（既不产事件也不报错），`endTurn` 永不触发 → `release()` 永不被调用 →
     * 续租线程常驻。实测一次完整 e2e 套件后堆积 28 个 `turn-renew` 线程，SDK 执行线程池
     * 被占满后**所有新 turn 都无法推进**（`/health` 仍正常，故就绪探针无法发现）。
     * 硬上限保证任何 turn 的守护线程最终必然退出，与客户端行为解耦。
     */
    private final long bornNanos = System.nanoTime();

    /**
     * guard 硬寿命：到期即自行停续租并释放租约。取值覆盖正常长任务
     * （LLM 长推理 + 多轮工具通常 <15 分钟），仅用于兜住泄漏路径。
     */
    static final long MAX_LIFETIME_NANOS = java.time.Duration.ofMinutes(
        Long.getLong("agent.cleanup.turn-lease-max-lifetime-minutes", 15L)).toNanos();

    private final long maxLifetimeNanos;
    private volatile Runnable onForceRelease;
    private volatile Thread forceReleasingThread;
    private volatile Thread releasingThread;

    /** 丢锁终态帧的一次性闸门（见 {@link #tryMarkLostNotified()}） */
    private final AtomicBoolean lostNotified = new AtomicBoolean(false);

    public TurnLeaseGuard(TurnLeaseStore store, String sessionId, String token) {
        this(store, sessionId, token, MAX_LIFETIME_NANOS);
    }

    TurnLeaseGuard(TurnLeaseStore store, String sessionId, String token, long maxLifetimeNanos) {
        this.store = store;
        this.sessionId = sessionId;
        this.token = token;
        this.maxLifetimeNanos = maxLifetimeNanos;
        this.lostAfterNanos = lostAfterNanos(store);
        this.lastHeldNanos = System.nanoTime();
        this.renewer = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "turn-renew-" + Math.abs(sessionId.hashCode()));
            t.setDaemon(true);
            return t;
        });
        startRenew();
    }

    public void setOnForceRelease(Runnable callback) {
        this.onForceRelease = callback;
    }

    public String token() {
        return token;
    }

    /**
     * 是否已失去执行权。置位后调用方必须停止写入该 session 的事件
     * （不能走 flush/closeSession——那会把按旧 seq 区间分配的行写下去）。
     *
     * <p><b>时间判据由调用方（写入侧）求值</b>，而不是只读续租线程置的标志位。原因是续租
     * 线程自己也可能不再转动——JDBC 连接挂死、长 GC、线程饥饿——那时一拍都不会来，
     * 标志位永远不置位，而租约其实早已到期、别的副本随时可能接管。把判据放在这里，
     * 那种情况下照样停手。
     *
     * <p>{@code released} 参与判断：HITL 暂停点与 turn 正常结束都会**有意**让出锁，
     * 那之后不再续租，时间判据当然会超时——但那不是被抢占，必须排除在外，否则
     * AGENT_END 之后残留的事件会被误判成丢锁、把该刷的缓冲丢掉。
     */
    public boolean isLost() {
        LifecycleState current = lifecycleState.get();
        return current == LifecycleState.LOST_BY_TAKEOVER
            || current == LifecycleState.FORCE_RELEASING
            || (current == LifecycleState.ACTIVE && System.nanoTime() - lastHeldNanos > lostAfterNanos);
    }

    public boolean isForceReleasing() {
        return lifecycleState.get() == LifecycleState.FORCE_RELEASING;
    }

    public boolean isForceReleasingByOtherThread() {
        return onForceRelease != null
            && lifecycleState.get() == LifecycleState.FORCE_RELEASING
            && forceReleasingThread != Thread.currentThread();
    }

    public boolean isReleasingByOtherThread() {
        return lifecycleState.get() == LifecycleState.RELEASING
            && releasingThread != Thread.currentThread();
    }

    public String lostReason() {
        return lifecycleState.get() == LifecycleState.FORCE_RELEASING
            ? "max_lifetime_exceeded"
            : "lease_lost";
    }

    public boolean tryMarkLostNotified() {
        if (lostNotified.compareAndSet(false, true)) {
            lifecycleState.compareAndSet(LifecycleState.ACTIVE, LifecycleState.LOST_BY_TAKEOVER);
            renewer.shutdown();
            return true;
        }
        return false;
    }

    public boolean beginRelease() {
        if (System.nanoTime() - lastHeldNanos > lostAfterNanos) {
            markLost("lease expired before beginRelease");
            return false;
        }
        if (lifecycleState.compareAndSet(LifecycleState.ACTIVE, LifecycleState.RELEASING)) {
            releasingThread = Thread.currentThread();
            renewer.shutdown();
            return true;
        }
        return false;
    }

    public void release() {
        LifecycleState prev = lifecycleState.getAndUpdate(
            s -> (s == LifecycleState.ACTIVE || s == LifecycleState.RELEASING)
                ? LifecycleState.RELEASED : s);
        if (prev == LifecycleState.ACTIVE || prev == LifecycleState.RELEASING) {
            releasingThread = null;
            renewer.shutdownNow();
            store.release(sessionId, token);
            log.info("Turn lease released: sid={}", sessionId);
        } else if (prev == LifecycleState.LOST_BY_TAKEOVER) {
            renewer.shutdownNow();
            log.info("Turn lease already lost, skipping release: sid={}", sessionId);
        }
    }

    @Override
    public void close() {
        release();
    }

    private void startRenew() {
        long intervalMs = Math.max(1, store.renewInterval().toMillis());
        renewer.scheduleWithFixedDelay(this::renewOnce, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void renewOnce() {
        if (lifecycleState.get() != LifecycleState.ACTIVE) {
            return;
        }
        if (System.nanoTime() - bornNanos > maxLifetimeNanos) {
            if (lifecycleState.compareAndSet(LifecycleState.ACTIVE, LifecycleState.FORCE_RELEASING)) {
                forceReleasingThread = Thread.currentThread();
                log.error("Turn lease guard exceeded max lifetime ({}min), force releasing (sid={}) —— "
                    + "turn 可能卡死（客户端断连后无终态），本兜底防续租线程泄漏",
                    maxLifetimeNanos / 60_000_000_000L, sessionId);
                renewer.shutdown();
                try {
                    Runnable cb = onForceRelease;
                    if (cb != null) {
                        try {
                            cb.run();
                        } catch (Exception e) {
                            log.warn("Force release cleanup callback failed (sid={}): {}", sessionId, e.getMessage());
                        }
                    }
                } finally {
                    forceReleasingThread = null;
                    try {
                        store.release(sessionId, token);
                    } catch (Exception e) {
                        log.warn("Force release of turn lease failed (sid={}): {}", sessionId, e.getMessage());
                    }
                }
            }
            return;
        }
        switch (store.renew(sessionId, token)) {
            case HELD -> lastHeldNanos = System.nanoTime();
            case LOST -> markLost("takeover detected (renew matched 0 rows)");
            case ERROR -> {
                if (System.nanoTime() - lastHeldNanos > lostAfterNanos) {
                    markLost("renew has been failing for over " + lostAfterNanos + "ns");
                } else {
                    log.warn("Turn lease renew errored (sid={}), retrying at next tick", sessionId);
                }
            }
        }
    }

    private void markLost(String reason) {
        if (lifecycleState.compareAndSet(LifecycleState.ACTIVE, LifecycleState.LOST_BY_TAKEOVER)
                || lifecycleState.compareAndSet(LifecycleState.RELEASING, LifecycleState.LOST_BY_TAKEOVER)) {
            log.error("Turn lease LOST (sid={}): {} —— 执行副本必须立即停止写入该 session 的事件",
                sessionId, reason);
        }
        renewer.shutdown();
    }

    /**
     * 到「必须停手」的时长：{@code max(renewInterval, ttl - renewInterval)}。
     *
     * <p><b>为什么不是 ttl</b>：接管方在 {@code expires_at} 一过就能得手，而本副本对租约状态
     * 的认知粒度是一拍续租。取 {@code ttl - renewInterval} 意味着在别人**可能**接管之前
     * 就停手，而不是等确认自己已经被踢掉。
     *
     * <p><b>为什么有 renewInterval 这个下限</b>：配置失当（interval ≥ ttl）会让
     * {@code ttl - interval} 变成 0 或负数，那样每个 turn 刚开头就自称丢锁。至少给一拍机会。
     */
    private static long lostAfterNanos(TurnLeaseStore store) {
        var interval = store.renewInterval();
        var bound = store.ttl().minus(interval);
        if (bound.compareTo(interval) < 0) {
            bound = interval;
        }
        return Math.max(1L, bound.toNanos());
    }
}
