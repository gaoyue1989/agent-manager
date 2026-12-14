package io.agentmanager.framework.service;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * TurnLeaseGuard 续租处置单测。
 *
 * <p>钉住两件在真实故障下才会显形的事：
 * <ol>
 *   <li>瞬时故障（DB 抖动）不停止续租——旧实现把每个 false 都当接管，
 *       {@code renewer.shutdownNow()} 一次，于是「一次连接池抖动 = 永久停掉续租」，
 *       TTL 过后另一个副本接管，而本副本仍在执行、仍在写，两侧 seq 区间重叠。</li>
 *   <li>丢锁判据由**写入侧**按时间求值，而不是只读续租线程置的标志位——续租线程
 *       自己也可能不再转动（连接挂死、长 GC），那时一拍都不会来。</li>
 * </ol>
 *
 * <p>亚秒续租间隔之所以可行，依赖 guard 改用毫秒调度——原实现 {@code toSeconds()}
 * 会把 20ms 截断成 0，变成忙轮询。
 */
@ExtendWith(MockitoExtension.class)
class TurnLeaseGuardTest {

    @Mock private TurnLeaseStore store;

    private TurnLeaseGuard guard;

    @AfterEach
    void tearDown() {
        if (guard != null) {
            guard.release();
        }
    }

    private void stubIntervals(Duration renewInterval, Duration ttl) {
        when(store.renewInterval()).thenReturn(renewInterval);
        when(store.ttl()).thenReturn(ttl);   // 判据在构造时就算出来，必然被读
    }

    @Test
    void transientErrorsKeepRetryingAndDoNotMarkLost() {
        // 判据 max(20ms, 30s-20ms) ≈ 30s，远大于观察窗口：故障没持续到判据就不得算丢锁
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.ERROR);

        guard = new TurnLeaseGuard(store, "sid", "tok");

        assertTrue(renewCalledAtLeast(3, 2000), "瞬时故障必须继续重试，而不是停掉续租");
        assertFalse(guard.isLost(), "未超过判据的续租故障不得判定为丢锁");
    }

    @Test
    void errorsPersistingBeyondBoundMarkLost() {
        // 判据 = max(20ms, 60ms-20ms) = 40ms
        stubIntervals(Duration.ofMillis(20), Duration.ofMillis(60));
        when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.ERROR);

        guard = new TurnLeaseGuard(store, "sid", "tok");

        assertTrue(awaitTrue(guard::isLost, 2000),
            "续租故障持续超过判据说明租约随时可能被接管，必须判定丢锁");
    }

    @Test
    void detectsLossEvenWhenRenewerThreadIsStuck() {
        // 续租线程卡在 renew 里（连接挂死 / 长 GC / 线程饥饿）：一拍都不会完成。
        // 若 isLost() 只读续租线程置的标志位，这里永远返回 false——而租约其实早已到期。
        var stuck = new CountDownLatch(1);
        stubIntervals(Duration.ofMillis(20), Duration.ofMillis(60));
        when(store.renew("sid", "tok")).thenAnswer(inv -> {
            try {
                stuck.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return TurnLeaseStore.RenewOutcome.HELD;
        });

        guard = new TurnLeaseGuard(store, "sid", "tok");

        assertTrue(awaitTrue(guard::isLost, 2000),
            "续租线程不再转动时，写入侧必须自己按时间判据停手");
        stuck.countDown();
    }

    @Test
    void stopsBeforeTakeoverIsPossibleNotAtExpiry() {
        // 判据是 ttl - renewInterval 而不是 ttl：接管方在 expires_at 一过就能得手，
        // 等确认自己已经被踢掉再停手就晚了。ttl=6s / interval=3s → 判据 3s。
        // 若是 ttl=6s，下面 4.5s 那次断言就会失败。
        stubIntervals(Duration.ofSeconds(3), Duration.ofSeconds(6));
        // 本用例靠**读写侧的时间判据**在 3s 处停手，与第一拍续租（同样在 3s）是竞态，
        // 谁先谁后不影响结论——renew 可能一次都没被调到，故 lenient
        lenient().when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.ERROR);

        guard = new TurnLeaseGuard(store, "sid", "tok");

        sleep(1000);
        assertFalse(guard.isLost(), "才过 1s（判据 3s），不该已经判定丢锁");
        assertTrue(awaitTrue(guard::isLost, 3500),
            "判据是 3s：必须在 6s 到期之前就停手，不能等到租约真的过期");
    }

    @Test
    void lostMarksImmediately() {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.LOST);

        guard = new TurnLeaseGuard(store, "sid", "tok");

        assertTrue(awaitTrue(guard::isLost, 2000), "真被接管必须立刻判定丢锁");
    }

    @Test
    void healthyRenewNeverMarksLost() {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.HELD);

        guard = new TurnLeaseGuard(store, "sid", "tok");

        assertTrue(renewCalledAtLeast(3, 1000), "正常路径应持续续租");
        sleep(300);
        // 20ms 间隔 → 300ms 内约 15 次。若间隔被 toSeconds() 截断成 0（或被 max(1,·) 兜成 1ms），
        // 这里会变成数百次——钉住「按毫秒调度」这个修正
        int calls = renewCallCount();
        assertTrue(calls < 100, "续租退化成忙轮询了：300ms 内调用了 " + calls + " 次");
        assertFalse(guard.isLost());
    }

    @Test
    void releasedTurnIsNotReportedAsLost() {
        // HITL 暂停点与 AGENT_END 都会主动 release：那是有意的执行段边界，不是被抢占。
        // 时间判据在 release 之后必然超时（已经不再续租），必须被排除——否则 AGENT_END
        // 之后残留的事件会被误判成丢锁，把本该刷出的缓冲丢掉。
        stubIntervals(Duration.ofMillis(20), Duration.ofMillis(60));
        lenient().when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.HELD);

        guard = new TurnLeaseGuard(store, "sid", "tok");
        guard.release();
        sleep(300);   // 远超判据（40ms）

        assertFalse(guard.isLost(), "主动让出锁之后不得再报丢锁");
    }

    @Test
    void lostNotificationGateOpensOnlyOnce() {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.LOST);

        guard = new TurnLeaseGuard(store, "sid", "tok");
        assertTrue(awaitTrue(guard::isLost, 2000));

        assertTrue(guard.tryMarkLostNotified(), "首次调用应当拿到闸门");
        assertFalse(guard.tryMarkLostNotified(),
            "handleEventAndEmit 每个事件都进来一次，终态帧只能发一帧");
    }

    @Test
    void confirmedLossIsNotUndoneByALaterSuccessfulRenew() throws Exception {
        // 时间判据判丢锁（续租线程卡住）之后，若续租线程又恢复并成功续上一拍，
        // lastHeldNanos 会被刷新、时间判据重新成立——不把 lost 钉死的话 turn 会「复活」，
        // 后续事件重新走上落库路径，就又回到与新 owner 抢 seq 的老问题。
        // 判据 = max(1s, 4s-1s) = 3s：第一拍在 1s 处卡住，时间判据在 3s 触发丢锁；
        // 放行后那笔续租成功返回、lastHeldNanos 被刷到 3.05s，如果没有钉死 lost，
        // isLost() 要等到 6.05s 才会被时间判据重新点亮——所以在 3.65s 处取样才分辨得出。
        var unblock = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        stubIntervals(Duration.ofSeconds(1), Duration.ofSeconds(4));
        when(store.renew("sid", "tok")).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                try {
                    unblock.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return TurnLeaseStore.RenewOutcome.HELD;   // 随后「恢复正常」
        });

        guard = new TurnLeaseGuard(store, "sid", "tok");
        assertTrue(awaitTrue(guard::isLost, 8000), "续租卡住超过判据应判丢锁");
        assertTrue(guard.tryMarkLostNotified());

        unblock.countDown();
        sleep(600);   // 落在「刷新后、时间判据重新点亮前」的窗口内

        assertTrue(guard.isLost(),
            "已确认丢锁（并已通知调用方停写）之后，续租侥幸成功也不得翻回「未丢锁」");
    }

    @Test
    void releaseDoesNotTouchLeaseAfterLoss() {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.LOST);

        guard = new TurnLeaseGuard(store, "sid", "tok");
        assertTrue(awaitTrue(guard::isLost, 2000));
        guard.release();

        // 行已属于接管者：DELETE 有 token 校验不会误删，但也不该谎称是自己释放的
        verify(store, never()).release("sid", "tok");
    }

    @Test
    void releaseDeletesLeaseOnHealthyPath() {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        // 本用例 release 紧接构造，续租线程未必来得及跑一次——stub 备而不用，故 lenient
        lenient().when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.HELD);

        guard = new TurnLeaseGuard(store, "sid", "tok");
        guard.release();

        verify(store).release("sid", "tok");
    }

    /** 上游 TurnLease 契约（gateway 在 turn 收尾 doFinally 关闭租约）：close 幂等且不抛 */
    @Test
    void satisfiesUpstreamTurnLeaseCloseContract() {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        lenient().when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.HELD);

        guard = new TurnLeaseGuard(store, "sid", "tok");
        assertInstanceOf(io.agentscope.harness.agent.gateway.TurnLease.class, guard);

        assertDoesNotThrow(guard::close);
        assertDoesNotThrow(guard::close);
        verify(store, times(1)).release("sid", "tok");
    }

    @Test
    void defaultMaxLifetimeIs15Minutes() {
        assertNull(System.getProperty("agent.cleanup.turn-lease-max-lifetime-minutes"),
            "测试环境未覆盖系统属性时应校验默认硬寿命");
        assertEquals(Duration.ofMinutes(15).toNanos(), TurnLeaseGuard.MAX_LIFETIME_NANOS,
            "TurnLeaseGuard 默认硬寿命上限应为 15 分钟");
    }

    // ===== 辅助方法 =====

    /** 续租线程在另一个线程上追加调用记录，读取时容忍并发写 */
    private int renewCallCount() {
        try {
            return (int) mockingDetails(store).getInvocations().stream()
                .filter(i -> "renew".equals(i.getMethod().getName())).count();
        } catch (Exception e) {
            return 0;   // 正在并发追加，下一轮再看
        }
    }

    @Test
    void maxLifetimeForceReleaseMarksLostAndRunsCleanupCallback() {
        var store = mock(TurnLeaseStore.class);
        when(store.renewInterval()).thenReturn(Duration.ofMillis(20));
        when(store.ttl()).thenReturn(Duration.ofSeconds(10));
        var callbackCount = new java.util.concurrent.atomic.AtomicInteger(0);

        var guard = new TurnLeaseGuard(store, "sid-life", "tok-life", 0L);
        guard.setOnForceRelease(callbackCount::incrementAndGet);

        assertTrue(awaitTrue(guard::isLost, 2000));
        assertTrue(awaitTrue(() -> callbackCount.get() == 1, 2000));
        verify(store, times(1)).release("sid-life", "tok-life");
        guard.release();
        assertEquals(1, callbackCount.get());
    }

    @Test
    void normalReleaseDoesNotTriggerOnForceReleaseCallback() {
        var store = mock(TurnLeaseStore.class);
        when(store.renewInterval()).thenReturn(Duration.ofMillis(50));
        when(store.ttl()).thenReturn(Duration.ofSeconds(10));
        var callbackCount = new java.util.concurrent.atomic.AtomicInteger(0);

        var guard = new TurnLeaseGuard(store, "sid-norm", "tok-norm", Duration.ofMinutes(15).toNanos());
        guard.setOnForceRelease(callbackCount::incrementAndGet);
        guard.release();

        assertFalse(guard.isLost());
        assertEquals(0, callbackCount.get());
        verify(store, times(1)).release("sid-norm", "tok-norm");
    }

    private boolean renewCalledAtLeast(int n, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (renewCallCount() >= n) {
                return true;
            }
            sleep(10);
        }
        return false;
    }

    private static boolean awaitTrue(BooleanSupplier cond, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return true;
            }
            sleep(10);
        }
        return false;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void maxLifetimeForceReleaseRunsCallbackBeforeStoreReleaseAndReportsReason() {
        when(store.renewInterval()).thenReturn(Duration.ofMillis(15));
        when(store.ttl()).thenReturn(Duration.ofSeconds(10));
        var events = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        org.mockito.Mockito.doAnswer(inv -> {
            events.add("store.release");
            return null;
        }).when(store).release("sid-order", "tok-order");

        var guard = new TurnLeaseGuard(store, "sid-order", "tok-order", 0L);
        guard.setOnForceRelease(() -> {
            assertEquals("max_lifetime_exceeded", guard.lostReason());
            assertTrue(guard.isForceReleasing());
            events.add("callback");
        });

        assertTrue(awaitTrue(() -> events.size() == 2, 1_500));
        assertEquals(java.util.List.of("callback", "store.release"), events);
        guard.release();
        verify(store, times(1)).release("sid-order", "tok-order");
    }

    @Test
    void concurrentNormalReleaseAndMaxLifetimeAlwaysReleasesStoreExactlyOnce() {
        when(store.renewInterval()).thenReturn(Duration.ofMillis(1));
        when(store.ttl()).thenReturn(Duration.ofSeconds(10));
        for (int i = 0; i < 40; i++) {
            String sid = "sid-race-" + i;
            String tok = "tok-race-" + i;
            var releaseCalls = new java.util.concurrent.atomic.AtomicInteger();
            org.mockito.Mockito.doAnswer(inv -> {
                releaseCalls.incrementAndGet();
                return null;
            }).when(store).release(sid, tok);

            var guard = new TurnLeaseGuard(store, sid, tok, 0L);
            guard.release();
            assertTrue(awaitTrue(() -> releaseCalls.get() >= 1, 1_000));
            assertEquals(1, releaseCalls.get());
        }
    }


    @Test
    void beginReleaseBlocksMaxLifetimeForceReleaseUntilNormalReleaseRuns() {
        when(store.renewInterval()).thenReturn(Duration.ofMillis(10));
        when(store.ttl()).thenReturn(Duration.ofSeconds(10));
        var cbCount = new java.util.concurrent.atomic.AtomicInteger();

        var guard = new TurnLeaseGuard(store, "sid-begin", "tok-begin", 0L);
        guard.setOnForceRelease(cbCount::incrementAndGet);
        boolean claimed = guard.beginRelease();
        if (claimed) {
            sleep(60);
            assertEquals(0, cbCount.get());
            verify(store, times(0)).release("sid-begin", "tok-begin");
            guard.release();
            verify(store, times(1)).release("sid-begin", "tok-begin");
        } else {
            assertTrue(awaitTrue(() -> cbCount.get() == 1, 1_000));
            guard.release();
            verify(store, times(1)).release("sid-begin", "tok-begin");
        }
    }


    @Test
    void beginReleaseReturnsFalseAndMarksLostWhenLeaseExpiredByTime() {
        when(store.renewInterval()).thenReturn(Duration.ofMillis(10));
        when(store.ttl()).thenReturn(Duration.ofMillis(25));
        when(store.renew("sid-exp", "tok-exp")).thenReturn(TurnLeaseStore.RenewOutcome.ERROR);

        var guard = new TurnLeaseGuard(store, "sid-exp", "tok-exp", Duration.ofMinutes(5).toNanos());
        assertTrue(awaitTrue(guard::isLost, 1_000));
        assertFalse(guard.beginRelease());
        assertTrue(guard.isLost());
        guard.release();
        verify(store, times(0)).release("sid-exp", "tok-exp");
    }

    @Test
    void releasingStateIsVisibleToOtherThreadsOnlyWhileReleaseInProgress() throws Exception {
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        lenient().when(store.renew("sid", "tok")).thenReturn(TurnLeaseStore.RenewOutcome.HELD);

        guard = new TurnLeaseGuard(store, "sid", "tok");
        assertTrue(guard.beginRelease(), "ACTIVE→RELEASING 抢到收尾权，登记 releasingThread=当前线程");

        var sampledWhileReleasing = new java.util.concurrent.atomic.AtomicBoolean(false);
        var sampledAfterRelease = new java.util.concurrent.atomic.AtomicBoolean(false);
        var sampled = new CountDownLatch(1);
        var releasedByOwner = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            sampledWhileReleasing.set(guard.isReleasingByOtherThread());
            sampled.countDown();
            try {
                releasedByOwner.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            sampledAfterRelease.set(guard.isReleasingByOtherThread());
        });
        other.start();
        assertTrue(sampled.await(5, TimeUnit.SECONDS));

        assertFalse(guard.isReleasingByOtherThread(), "登记了 releasingThread 的本人不算他线程");
        assertTrue(sampledWhileReleasing.get(), "RELEASING 态对他线程可见：迟到收尾者必须让位");

        guard.release();
        releasedByOwner.countDown();
        other.join(5000);

        assertFalse(sampledAfterRelease.get(), "release 之后已到 RELEASED，他线程不得再报 releasing");
    }

    @Test
    void renewLossAfterBeginReleaseTransitionsReleasingToLostByTakeover() {
        // beginRelease 已把状态推进到 RELEASING（续租闸门已关）之后，阻塞在 store.renew
        // 里的那一拍仍可能带回 LOST（接管发生在这个极短窗口内）：必须照常迁移到丢锁态，
        // 否则收尾路径会把属于接管者的窗口当健康租约去 flush、与新 owner 重叠写 seq。
        // lostAfter 取 ≈30s 排除时间判据干扰：isLost 只能来自 RELEASING→LOST_BY_TAKEOVER 迁移。
        var stuck = new CountDownLatch(1);
        stubIntervals(Duration.ofMillis(20), Duration.ofSeconds(30));
        when(store.renew("sid", "tok")).thenAnswer(inv -> {
            try {
                stuck.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return TurnLeaseStore.RenewOutcome.LOST;
        });

        guard = new TurnLeaseGuard(store, "sid", "tok");

        assertTrue(renewCalledAtLeast(1, 1000),
            "renewOnce 已通过 ACTIVE 检查并阻塞在 store.renew 中");
        assertFalse(guard.isLost(), "阻塞期间尚未返回 LOST，不得提前判定丢锁");
        assertTrue(guard.beginRelease(), "ACTIVE→RELEASING 抢到收尾权");

        stuck.countDown();

        assertTrue(awaitTrue(guard::isLost, 2000),
            "RELEASING 途中收到 LOST 必须迁移到丢锁态");
        assertEquals("lease_lost", guard.lostReason(),
            "接管丢锁的终态帧原因与 FORCE_RELEASING 的 max_lifetime_exceeded 区分");
        guard.release();
        verify(store, never()).release("sid", "tok");
    }

}
