package io.agentmanager.framework.service;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.lettuce.core.RedisConnectionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.http.codec.ServerSentEvent;

import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * SessionEventTailer 终止判定单测（durable-sse-multinode-plan §3.4.2）。
 *
 * <p>判定表：
 * <ul>
 *   <li>lease 被持有 → running</li>
 *   <li>lease 释放 + 最新事件终态（AGENT_END / error）→ finished</li>
 *   <li>lease 释放 + 有待确认上下文 → finished（HITL 是 turn 边界）</li>
 *   <li>lease 释放 + 最新事件非终态 + 无待确认 → interrupted</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class SessionEventTailerTest {

    @Mock
    private SessionEventStore eventStore;

    @Mock
    private TurnLeaseStore turnLeaseStore;

    @Mock
    private AgentRuntimeService runtimeService;

    private SessionEventTailer tailer;

    @BeforeEach
    void setUp() {
        tailer = new SessionEventTailer(eventStore, turnLeaseStore, runtimeService,
            Duration.ofMillis(50));
    }

    @Test
    void runningWhenLeaseHeld() {
        when(turnLeaseStore.isHeld("sid-1")).thenReturn(true);
        var probe = tailer.probe("sid-1");
        assertTrue(probe.running());
        assertFalse(probe.finished());
        assertFalse(probe.interrupted());
        // lease 被持有时不应产生额外查询
        verifyNoInteractions(eventStore);
    }

    @Test
    void finishedWhenLatestIsAgentEnd() {
        when(turnLeaseStore.isHeld("sid-2")).thenReturn(false);
        when(eventStore.findLatest("sid-2")).thenReturn(
            new SessionEventStore.EnvelopedEvent(10, "AGENT_END", "{}", "rid"));
        var probe = tailer.probe("sid-2");
        assertTrue(probe.finished());
        assertFalse(probe.interrupted());
    }

    @Test
    void finishedWhenHitlPendingConfirm() {
        when(turnLeaseStore.isHeld("sid-3")).thenReturn(false);
        when(eventStore.findLatest("sid-3")).thenReturn(
            new SessionEventStore.EnvelopedEvent(7, "permission_ask", "{}", "rid"));
        when(runtimeService.findPendingConfirm("sid-3")).thenReturn(java.util.Map.of("tools", "[]"));
        var probe = tailer.probe("sid-3");
        assertTrue(probe.finished());
        assertFalse(probe.interrupted());
    }

    @Test
    void interruptedWhenNoLeaseNoPendingNoTerminal() {
        when(turnLeaseStore.isHeld("sid-4")).thenReturn(false);
        when(eventStore.findLatest("sid-4")).thenReturn(
            new SessionEventStore.EnvelopedEvent(7, "TEXT_BLOCK_DELTA", "{}", "rid"));
        when(runtimeService.findPendingConfirm("sid-4")).thenReturn(null);
        var probe = tailer.probe("sid-4");
        assertTrue(probe.interrupted());
        assertFalse(probe.finished());
    }

    @Test
    void cancelledIsTerminalAndFinishesTurn() {
        assertTrue(SessionEventTailer.isTerminalType("cancelled"),
            "用户停止的合成终态帧必须参与收流判定");
        when(turnLeaseStore.isHeld("sid-cancel")).thenReturn(false);
        when(eventStore.findLatest("sid-cancel")).thenReturn(
            new SessionEventStore.EnvelopedEvent(11, "cancelled", "{}", "rid"));
        var probe = tailer.probe("sid-cancel");
        assertTrue(probe.finished());
        assertFalse(probe.interrupted());
    }


    @Test
    void finishedWhenNoEventsAtAll() {
        when(turnLeaseStore.isHeld("sid-5")).thenReturn(false);
        when(eventStore.findLatest("sid-5")).thenReturn(null);
        var probe = tailer.probe("sid-5");
        assertTrue(probe.finished());
        assertFalse(probe.interrupted());
    }

    @Test
    void probeWithPreFetchedDataUsesThem() {
        when(turnLeaseStore.isHeld("sid-6")).thenReturn(false);
        var latest = new SessionEventStore.EnvelopedEvent(3, "AGENT_END", "{}", "rid");
        var probe = tailer.probe("sid-6", latest, false);
        assertTrue(probe.finished());
        // 不应再自行查询
        verifyNoInteractions(eventStore, runtimeService);
    }

    @Test
    void terminalErrorTypeCountsAsFinished() {
        when(turnLeaseStore.isHeld("sid-7")).thenReturn(false);
        when(eventStore.findLatest("sid-7")).thenReturn(
            new SessionEventStore.EnvelopedEvent(4, "error", "{}", "rid"));
        assertTrue(tailer.probe("sid-7").finished());
    }

    // ===== tail：回放 + 游标追赶（观察者路径，只读 DB） =====

    @Test
    void tailReplaysThenEmitsDoneWhenTurnFinished() {
        // 回放取 seq>0 拿到 delta；追赶以游标 1 继续，拿到 AGENT_END → 补 done 帧
        when(eventStore.queryAfter("sid-t1", "rid", 0)).thenReturn(Flux.just(
            new SessionEventStore.EnvelopedEvent(1, "TEXT_BLOCK_DELTA",
                "{\"type\":\"TEXT_BLOCK_DELTA\",\"delta\":\"hi\"}", "rid")));
        when(eventStore.queryAfter("sid-t1", "rid", 1)).thenReturn(Flux.just(
            new SessionEventStore.EnvelopedEvent(2, "AGENT_END", "{}", "rid")));

        // 帧序：回放的 delta(seq=1) → 就绪 comment → 追赶到的终态事件(seq=2，证明游标从 1 续起) → 补的 done 帧
        StepVerifier.create(tailer.tail("sid-t1", "rid", 0))
            .expectNextMatches(sse -> sse.data() != null && sse.data().contains("hi"))
            .expectNextMatches(sse -> SessionEventTailer.READY_COMMENT.equals(sse.comment()))
            .expectNextMatches(sse -> "2".equals(sse.id()) && sse.data() != null
                && sse.data().contains("\"replyId\":\"rid\""))
            .expectNextMatches(sse -> sse.data() != null && sse.data().contains("done"))
            .verifyComplete();
    }

    @Test
    void tailFailsVisiblyWhenReplayReadFailsInsteadOfCompletingEmpty() {
        // 回放读**失败**、但紧随其后的追赶读**成功**（Redis 抖一下又恢复）——这是最危险的一种：
        // 若把回放错误抹平成空流，调用方会收到一个干净 complete 的 done 帧，前端据此认为 turn
        // 已正常结束，而实际上**一条事件都没回放出来**，历史静默缺失且无人知晓。
        // 故回放错误必须原样上抛。任何 onErrorResume(e -> Flux.empty()) 都会被本用例拦下。
        when(eventStore.queryAfter("sid-down", null, 0))
            .thenReturn(Flux.error(new RedisConnectionException("redis down")))  // 回放：读失败
            .thenReturn(Flux.empty());                                           // 追赶：读成功、无新事件

        StepVerifier.create(tailer.tail("sid-down", null, 0))
            .expectError(RedisConnectionException.class)
            .verify(Duration.ofSeconds(5));
    }

    @Test
    void tailEmitsReadyCommentSoAnIdleSubscriptionIsObservable() {
        // 4 个窗口同时订阅同一会话时，最"新"的那个窗口 afterSeq 已追平，回放为空、
        // 下一条事件可能很久才来：若服务端不先写一帧，客户端/代理在首字节前无法区分
        // 「已连上但空闲」与「连接没建立」。就绪帧必须是 comment（不触发 onmessage、
        // 无 id），且排在回放之后、实时事件之前。
        when(eventStore.queryAfter("sid-ready", null, 0)).thenReturn(Flux.empty());

        var first = tailer.tail("sid-ready", null, 0).next().block(Duration.ofSeconds(5));

        assertNotNull(first);
        assertEquals(SessionEventTailer.READY_COMMENT, first.comment(),
            "首帧应是连接就绪 comment: " + first);
        assertNull(first.data(), "就绪帧不得携带 data（否则会被当成业务事件渲染）");
        assertNull(first.id(), "就绪帧不得占用事件游标");
    }

    @Test
    void tailEmitsInterruptedWhenExecutorCrashed() {
        // 回放拿到 seq=4 的 delta；追赶以游标 4 继续，无新事件
        // → 首轮立即探测：lease 已释放、最新非终态、无待确认 → interrupted
        when(eventStore.queryAfter("sid-t2", "rid", 0)).thenReturn(Flux.just(
            new SessionEventStore.EnvelopedEvent(4, "TEXT_BLOCK_DELTA",
                "{\"type\":\"TEXT_BLOCK_DELTA\",\"delta\":\"partial\"}", "rid")));
        when(eventStore.queryAfter("sid-t2", "rid", 4)).thenReturn(Flux.empty());
        when(turnLeaseStore.isHeld("sid-t2")).thenReturn(false);
        when(eventStore.findLatest("sid-t2")).thenReturn(
            new SessionEventStore.EnvelopedEvent(4, "TEXT_BLOCK_DELTA", "{}", "rid"));
        when(runtimeService.findPendingConfirm("sid-t2")).thenReturn(null);

        StepVerifier.create(tailer.tail("sid-t2", "rid", 0))
            .expectNextMatches(sse -> sse.data().contains("partial"))
            .expectNextMatches(sse -> SessionEventTailer.READY_COMMENT.equals(sse.comment()))
            .expectNextMatches(sse -> sse.data().contains("interrupted"))
            .verifyComplete();
    }

    @Test
    void tailNeverTouchesLocalSink() {
        // 终止路径不应依赖任何进程内状态：本用例不含 SessionEventBus，
        // 若 tail 实现引用了本地 sink，构造期即失败。
        when(turnLeaseStore.isHeld("sid-t3")).thenReturn(false);
        when(eventStore.queryAfter("sid-t3", null, 0)).thenReturn(Flux.empty());
        when(eventStore.findLatest("sid-t3")).thenReturn(null);

        StepVerifier.create(tailer.tail("sid-t3", null, 0))
            .expectNextMatches(sse -> SessionEventTailer.READY_COMMENT.equals(sse.comment()))
            .expectNextMatches(sse -> sse.data().contains("done"))
            .verifyComplete();
    }

    @Test
    void observePathPayloadMatchesBusPayload() {
        // 同一事件：执行副本走本地 sink、观察者走 DB 追赶，前端必须拿到同样的 payload。
        // A1 后两条路径共用 AgentEventSseSerializer.toSseFrame 唯一实现；
        // 本用例逐字节比对，继续钉住帧构造不再漂移。
        var event = new SessionEventStore.EnvelopedEvent(
            3, "AGENT_END", "{\"type\":\"AGENT_END\"}", "rid-x");
        when(eventStore.queryAfter("sid-x", "rid-x", 0)).thenReturn(Flux.just(event));

        var bus = new SessionEventBus(eventStore,
            Duration.ofMillis(100), Duration.ofMinutes(5), 64);
        var viaSink = bus.subscribe("sid-x", 0, "rid-x").next().block();
        var observed = tailer.tail("sid-x", "rid-x", 0).next().block();

        assertNotNull(viaSink);
        assertNotNull(observed);
        assertEquals(viaSink.data(), observed.data(),
            "两条路径的 payload 必须一致（执行副本 vs 观察者）");
        assertEquals(viaSink.id(), observed.id());
        assertTrue(observed.data().contains("\"replyId\":\"rid-x\""),
            "观察者路径的 payload 未注入 replyId: " + observed.data());
        assertEquals("3", observed.id());
    }

    @Test
    void tailFollowsEventsWrittenByAnotherReplica() {
        // 场景：执行发生在 Pod A，观察者在 Pod B。
        // Pod B 没有该 session 的 sink，只能读 DB。
        when(eventStore.queryAfter("sid-x", "rid-x", 0))
            .thenReturn(Flux.empty())                                   // 回放：Pod A 尚未产出
            .thenReturn(Flux.empty())                                   // 追赶第 1 轮：仍为空
            .thenReturn(Flux.just(new SessionEventStore.EnvelopedEvent(1, "TEXT_BLOCK_DELTA",
                "{\"type\":\"TEXT_BLOCK_DELTA\",\"delta\":\"from-A\"}", "rid-x")));
        when(eventStore.queryAfter("sid-x", "rid-x", 1))
            .thenReturn(Flux.just(new SessionEventStore.EnvelopedEvent(2, "AGENT_END", "{}", "rid-x")));
        // 追赶第 1 轮为空时会立即探测一次：Pod A 仍在执行 → RUNNING → 继续轮询
        when(turnLeaseStore.isHeld("sid-x")).thenReturn(true);

        // 帧序与 tailReplaysThenEmitsDoneWhenTurnFinished 一致：
        // 空回放 → 就绪 comment → Pod A 写入的终态事件本身先发，随后才是本地补的 done 帧
        StepVerifier.create(tailer.tail("sid-x", "rid-x", 0))
            .expectNextMatches(sse -> SessionEventTailer.READY_COMMENT.equals(sse.comment()))
            .expectNextMatches(sse -> sse.data().contains("from-A"))
            .expectNextMatches(sse -> "2".equals(sse.id()))
            .expectNextMatches(sse -> sse.data().contains("done"))
            .verifyComplete();
    }

    @Test
    void tailEmitsHeartbeatWhileTurnStaysQuiet() {
        // 观察者路径以长静默为常态（执行在另一个副本上跑长工具调用）。没有 comment 帧，
        // 入口代理会在读超时处切断连接——这是被删掉的 SessionEventBus.subscribe 原本提供过的保障。
        when(turnLeaseStore.isHeld("sid-hb")).thenReturn(true);
        when(eventStore.queryAfter(eq("sid-hb"), isNull(), anyInt())).thenReturn(Flux.empty());

        var hbTailer = new SessionEventTailer(eventStore, turnLeaseStore, runtimeService,
            Duration.ofMillis(20), Duration.ofMillis(50));

        var frames = hbTailer.tail("sid-hb", null, -1)
            .take(3)
            .collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertEquals(3, frames.size());
        assertEquals(SessionEventTailer.READY_COMMENT, frames.get(0).comment(),
            "首帧应是连接就绪 comment（让客户端立刻知道已连上）: " + frames);
        assertTrue(frames.subList(1, 3).stream().allMatch(f -> "hb".equals(f.comment())),
            "静默期间应补 comment 心跳帧: " + frames);
    }

    @Test
    void tailDeliversTerminalEventThatLandsBetweenQueryAndProbe() {
        // 竞态：终止行恰好落在循环内的 queryAfter 与随后的 probe 之间——page 为空，
        // probe 却已判定 finished。若不补一次追赶查询，终止事件自身（这里是 error）
        // 会被静默丢弃，客户端只收到 done，把一次失败当成正常完成。
        var errRow = new SessionEventStore.EnvelopedEvent(
            5, "error", "{\"type\":\"error\",\"error\":\"boom\"}", "rid-race");
        // 第 1 次查询（循环内）终止行尚未落库；第 2 次（补发）拿到了
        when(eventStore.queryAfter("sid-race", null, -1))
            .thenReturn(Flux.empty(), Flux.just(errRow));
        when(turnLeaseStore.isHeld("sid-race")).thenReturn(false);
        // 最新事件已是终态 → probe 短路为 finished，不会再查 pendingConfirm
        when(eventStore.findLatest("sid-race")).thenReturn(errRow);

        var frames = tailer.tail("sid-race", null, -1).collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        var data = frames.stream().map(f -> f.data()).toList();
        assertTrue(data.stream().anyMatch(d -> d != null && d.contains("boom")),
            "终止事件必须送达，不能被 done 帧掩盖: " + data);
        assertTrue(data.get(data.size() - 1).contains("done"), "末帧仍应是 done: " + data);
    }

    @Test
    void concurrentViewersEachGetTheirOwnTail() {
        // 多标签页：第二个订阅者不再受 multicast 语义影响——
        // 每个订阅者独立读 DB，各自持有游标。
        when(eventStore.queryAfter(eq("sid-m"), isNull(), anyInt())).thenAnswer(inv -> {
            int cursor = inv.getArgument(2);
            if (cursor < 1) {
                return Flux.just(new SessionEventStore.EnvelopedEvent(1, "TEXT_BLOCK_DELTA",
                    "{\"type\":\"TEXT_BLOCK_DELTA\",\"delta\":\"shared\"}", null));
            }
            if (cursor < 2) {
                return Flux.just(new SessionEventStore.EnvelopedEvent(2, "AGENT_END", "{}", null));
            }
            return Flux.empty();
        });

        var a = tailer.tail("sid-m", null, 0).collectList().block(Duration.ofSeconds(5));
        var b = tailer.tail("sid-m", null, 0).collectList().block(Duration.ofSeconds(5));

        assertNotNull(a);
        assertNotNull(b);
        assertEquals(4, a.size(), "订阅者 A 应收到 delta + 就绪帧 + 终态事件 + done");
        assertEquals(4, b.size(), "订阅者 B 应收到 delta + 就绪帧 + 终态事件 + done");
        assertTrue(a.get(0).data().contains("shared"), "A 收到的首个业务事件应是 delta");
        assertTrue(b.get(0).data().contains("shared"), "B 收到的首个业务事件应是 delta");
        assertEquals(SessionEventTailer.READY_COMMENT, a.get(1).comment(),
            "回放之后应发就绪帧，两个订阅者各自独立收到");
        assertEquals(SessionEventTailer.READY_COMMENT, b.get(1).comment());
    }

    // ===== A2：空闲退避 =====

    @Test
    void pollSleepMsBacksOffToProbeIntervalCap() {
        // base=300（生产默认 tailPollMs）：600 → 1200 → 2000(封顶) → 2000 …
        assertEquals(300, SessionEventTailer.pollSleepMs(300, 0), "streak=0 应保持基频");
        assertEquals(600, SessionEventTailer.pollSleepMs(300, 1));
        assertEquals(1200, SessionEventTailer.pollSleepMs(300, 2));
        assertEquals(2000, SessionEventTailer.pollSleepMs(300, 3));
        assertEquals(2000, SessionEventTailer.pollSleepMs(300, 5));
        // base=50（既有测试的注入值）：完整退避序列
        long[] expected = {100, 200, 400, 800, 1600, 2000, 2000};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], SessionEventTailer.pollSleepMs(50, i + 1),
                "base=50, streak=" + (i + 1));
        }
        // base=5000（超过封顶的极端配置）：先 min 再 max 钳制，退避不得「反而提速」倒挂
        for (int s = 1; s <= 5; s++) {
            assertEquals(5000, SessionEventTailer.pollSleepMs(5000, s), "base=5000, streak=" + s);
        }
        // 属性：结果永不低于 base、不超过 max(PROBE_INTERVAL_MS, base)——缺任一层
        // 钳制都会与 tailPollMs 配置语义矛盾
        for (long base : new long[] {20, 50, 300, 5000}) {
            for (int s = 0; s <= 12; s++) {
                long v = SessionEventTailer.pollSleepMs(base, s);
                assertTrue(v >= base, "不得低于 base: base=" + base + " streak=" + s + " got=" + v);
                assertTrue(v <= Math.max(base, SessionEventTailer.PROBE_INTERVAL_MS),
                    "不得超过 max(PROBE, base): base=" + base + " streak=" + s + " got=" + v);
            }
        }
    }

    @Test
    void tailRecoversAndDeliversTerminalEventAfterIdleStreak() {
        // 退避-恢复：连续 3 次空页（sleep 100/200/400 逐级放宽）后出现 AGENT_END——
        // 事件一旦到达，非空页把 streak 归零，终态帧与 done 帧照常按序送达；
        // 终态帧 id=5 同时证明游标在空页期间保持、事件到达后推进
        when(turnLeaseStore.isHeld("sid-bk")).thenReturn(true);
        var terminal = new SessionEventStore.EnvelopedEvent(5, "AGENT_END",
            "{\"type\":\"AGENT_END\"}", "rid");
        when(eventStore.queryAfter("sid-bk", "rid", 0))
            .thenReturn(Flux.empty())
            .thenReturn(Flux.empty())
            .thenReturn(Flux.empty())
            .thenReturn(Flux.just(terminal));

        StepVerifier.create(tailer.tail("sid-bk", "rid", 0))
            .expectNextMatches(sse -> SessionEventTailer.READY_COMMENT.equals(sse.comment()))
            .expectNextMatches(sse -> "5".equals(sse.id()) && sse.data().contains("AGENT_END"))
            .expectNextMatches(sse -> sse.data() != null && sse.data().contains("done"))
            .verifyComplete();
    }

    @Test
    void probeCadenceStaysGatedUnderBackoff() {
        // 探测节奏回归（按观测窗口约定，不做「次数必然相等」断言）：4.5s 窗口内
        // 应有首轮立即探测 + 过渡期推迟后（~3.1s）至少一次门控探测；且探测次数
        // 必须远小于轮询次数——退避改变的是 sleep 节奏，2s 探测门控原样保留
        when(turnLeaseStore.isHeld("sid-cad")).thenReturn(true);
        when(eventStore.queryAfter(eq("sid-cad"), isNull(), anyInt())).thenReturn(Flux.empty());

        tailer.tail("sid-cad", null, -1)
            .take(Duration.ofMillis(4500))
            .collectList()
            .block(Duration.ofSeconds(10));

        int probes = (int) mockingDetails(turnLeaseStore).getInvocations().stream()
            .filter(i -> "isHeld".equals(i.getMethod().getName())).count();
        int polls = (int) mockingDetails(eventStore).getInvocations().stream()
            .filter(i -> "queryAfter".equals(i.getMethod().getName())).count();

        assertTrue(probes >= 2, "4.5s 窗口内至少 2 次探测（首轮立即 + 一次门控），实际 " + probes);
        assertTrue(polls > probes + 1,
            "探测必须保持降频门控（轮询次数明显多于探测次数）: polls=" + polls + " probes=" + probes);
    }

    // ===== 排队意图（turn_intent）与探测降频 =====

    @Test
    void failedTurnIntentEmitsErrorFrameAndCloses() {
        var intents = mock(TurnIntentStore.class);
        when(intents.find("sid-ifail")).thenReturn(
            new TurnIntentStore.Intent("rid-ifail", true, "turn_in_progress: queue timeout"));
        when(eventStore.queryAfter("sid-ifail", "rid-ifail", 0, false)).thenReturn(Flux.empty());

        var t = new SessionEventTailer(eventStore, turnLeaseStore, runtimeService,
            Duration.ofMillis(20), Duration.ofSeconds(10), intents);
        var frames = t.tail("sid-ifail", "rid-ifail", 0).collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertEquals(2, frames.size(), "排队失败应补就绪帧 + error 帧后收流: " + frames);
        assertEquals(SessionEventTailer.READY_COMMENT, frames.get(0).comment());
        assertTrue(frames.get(1).data() != null
                && frames.get(1).data().contains("\"type\":\"error\"")
                && frames.get(1).data().contains("turn_in_progress"),
            "error 帧必须携带失败原因: " + frames.get(1).data());
    }

    @Test
    void queuedTurnIntentIsNotClassifiedAsInterruptedWhileWaiting() {
        var intents = mock(TurnIntentStore.class);
        when(intents.find("sid-iqueue")).thenReturn(
            new TurnIntentStore.Intent("rid-iqueue", false, null));
        when(eventStore.queryAfter("sid-iqueue", "rid-iqueue", 0, false)).thenReturn(Flux.empty());

        var t = new SessionEventTailer(eventStore, turnLeaseStore, runtimeService,
            Duration.ofMillis(20), Duration.ofSeconds(10), intents);
        var frames = t.tail("sid-iqueue", "rid-iqueue", 0)
            .take(Duration.ofMillis(250))
            .collectList().block(Duration.ofSeconds(5));

        assertNotNull(frames);
        assertTrue(frames.stream().noneMatch(f -> f.data() != null && f.data().contains("interrupted")),
            "排队中的 turn 不能被判成 interrupted（租约可能还在上一轮手上）: " + frames);
    }

    @Test
    void probeSlowsDownOnlyAfterLongBusinessIdle() {
        assertEquals(SessionEventTailer.PROBE_INTERVAL_MS, SessionEventTailer.probeIntervalMs(0));
        assertEquals(SessionEventTailer.PROBE_INTERVAL_MS,
            SessionEventTailer.probeIntervalMs(SessionEventTailer.IDLE_PROBE_AFTER_MS - 1));
        assertEquals(SessionEventTailer.IDLE_PROBE_INTERVAL_MS,
            SessionEventTailer.probeIntervalMs(SessionEventTailer.IDLE_PROBE_AFTER_MS));
        assertEquals(SessionEventTailer.IDLE_PROBE_INTERVAL_MS,
            SessionEventTailer.probeIntervalMs(600_000));
    }

    // ===== 背压形态回归：Spring MVC SseEmitterSubscriber 的跨线程 request(1) =====

    /**
     * 复现 spring-webmvc 6.1 {@code AbstractEmitterSubscriber} 的消费方式：
     * 初始 request(1)，每次 {@code send} 完成后才在**另一个线程**上 request(1)。
     *
     * <p>旧实现（{@code Flux.create} + 生产者死循环）在第一页有多个事件时，会把除首帧外的
     * 其余帧留在 FluxCreate 队列里——跨线程 request 与生产者暂停叠加时不会被 drain，
     * 要等生成器下一次 {@code sink.next}（往往就是 turn 结束）才一次性吐出。表现即
     * 「刷新续传只回放已生成内容，之后不再流式输出」。
     *
     * <p>本用例只回放一页两帧、之后查询永远为空（turn 未结束），断言第二帧仍能按背压
     * 节奏送达。旧实现下第二帧会一直滞留到超时。
     */
    @Test
    void tailDeliversQueuedFrameWithDeferredCrossThreadDemand() throws Exception {
        // 可能在被取消前就完成断言，探测次数不固定——用 lenient 避免 UnnecessaryStubbing
        lenient().when(turnLeaseStore.isHeld("sid-defer")).thenReturn(true);
        List<SessionEventStore.EnvelopedEvent> page = List.of(
            new SessionEventStore.EnvelopedEvent(1, "TEXT_BLOCK_DELTA",
                "{\"type\":\"TEXT_BLOCK_DELTA\",\"delta\":\"a\"}", "rid"),
            new SessionEventStore.EnvelopedEvent(2, "TEXT_BLOCK_DELTA",
                "{\"type\":\"TEXT_BLOCK_DELTA\",\"delta\":\"b\"}", "rid"));
        when(eventStore.queryAfter(eq("sid-defer"), eq("rid"), anyInt())).thenAnswer(inv -> {
            int cursor = inv.getArgument(2);
            return cursor < 2 ? Flux.fromIterable(page.stream()
                .filter(e -> e.seq() > cursor).toList()) : Flux.empty();
        });

        var received = new CopyOnWriteArrayList<Integer>();
        var latch = new CountDownLatch(2);
        var subscriptionRef = new AtomicReference<Subscription>();
        ExecutorService demandExecutor = Executors.newSingleThreadExecutor();

        try {
            tailer.tail("sid-defer", "rid", 0).subscribe(new Subscriber<>() {
                @Override
                public void onSubscribe(Subscription s) {
                    subscriptionRef.set(s);
                    s.request(1);
                }

                @Override
                public void onNext(ServerSentEvent<String> frame) {
                    // comment 帧（: connected / : hb）没有 id，不算业务事件，但仍要按背压节奏要下一帧
                    if (frame.id() != null) {
                        received.add(Integer.parseInt(frame.id()));
                        latch.countDown();
                    }
                    // 模拟 SseEmitterSubscriber：send 完成后在异步线程继续要下一帧
                    demandExecutor.execute(() -> subscriptionRef.get().request(1));
                }

                @Override
                public void onError(Throwable t) { /* 本用例不断言 */ }

                @Override
                public void onComplete() { /* 本用例不断言 */ }
            });

            assertTrue(latch.await(3, TimeUnit.SECONDS),
                "第二帧必须在首帧发送完成、跨线程 request(1) 后立即送达，"
                    + "不能等 turn 结束（实际收到 " + received + "）");
            assertEquals(List.of(1, 2), received);
        } finally {
            var s = subscriptionRef.get();
            if (s != null) s.cancel();
            demandExecutor.shutdownNow();
        }
    }
}
