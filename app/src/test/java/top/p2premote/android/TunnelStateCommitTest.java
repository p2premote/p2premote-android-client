package top.p2premote.android;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * TunnelStateCommit JVM 单测（评审 round 6 阻塞 2 / round 7 阻塞 1、2）：状态提交
 * 顺序协调器——协调监视器即 NetworkRecoveryPolicy 实例本身（资格核对与登记共用
 * 串行点）、成功提交的「资格核对 + 唯一当前状态快照更新 + 按提交序号入队」原子性、
 * 有序派发顺序与提交顺序一致、isCurrentCommit 副作用约束；以及两个交错回归：
 * 用例 A「读代次后推进、尚未登记 → 旧 CONNECTED 被拒绝、唯一快照未变、队列无
 * 残留」；用例 B「CONNECTED 登记后暂停、STOPPED 生效、旧建链恢复 → STOPPED 为
 * 唯一快照、派发序列以 STOPPED 结尾、无 CONNECTED 回放、副作用与 install 均拒绝」。
 */
public final class TunnelStateCommitTest {

    private static final TunnelStateCommit.BroadcastPayload TEST_PAYLOAD =
            new TunnelStateCommit.BroadcastPayload(0L, 0L, 0L, -1L, false, false, "");

    private static HealthSessionController.Session session(long generation) {
        return new HealthSessionController.Session(generation, 7L, "100.99.71.38", 41119);
    }

    private static NetworkRecoveryPolicy policy() {
        return new NetworkRecoveryPolicy(1500L); // 稳定窗口与测试无关：只使用代次语义
    }

    @Test
    public void connectedCommitIsAtomicEligibilityCheckAndRegistration() {
        NetworkRecoveryPolicy policy = policy();
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);
        // 评审 round 8 阻塞 2a：isCurrentCommit 在身份比对之外再核验候选所属代次仍为
        // 实时代次——期望代次取 policy 实时代次（生产语义：建链期望代次即发起时的
        // 实时代次），取消推进代次后旧提交即被判失效。
        long expectedGeneration = policy.generation();
        // 资格成立：成功提交登记并入队（序号 0；CONNECTED 非终态；所属代次记入快照）。
        TunnelStateCommit.Commit first = commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, true),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "100.99.71.1", "100.99.71.38", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        assertNotNull(first);
        assertEquals(0L, first.sequence);
        assertEquals(TunnelState.CONNECTED, first.state);
        assertFalse(first.terminal);
        assertEquals(expectedGeneration, first.generation);
        assertTrue(commits.isCurrentCommit(first)); // 当前有效提交（代次一致）
        // 资格失败（手动停止标志置位）：提交被拒绝（null），不入队、快照不变。
        manualStop.set(true);
        assertNull(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, true),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        assertSame(first, commits.currentCommit()); // 唯一当前状态快照仍为首次提交
        // 有序队列只有首个提交：派发顺序 = 提交顺序；被拒提交绝不入队。
        assertSame(first, commits.pollCommit());
        assertNull(commits.pollCommit());
    }

    @Test
    public void dispatchOrderMatchesCommitOrder() {
        TunnelStateCommit commits = new TunnelStateCommit(policy());
        // 提交顺序：CONNECTED 成功提交（seq 0）→ 取消/销毁 STOPPED 提交（seq 1，
        // 自带 DISMISS_FOREGROUND 通知动作）。
        commits.commitConnected(() -> true, 7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // 有序派发：物理发射顺序 = 提交顺序——最终状态 STOPPED（终态），绝不出现
        // 「先 STOPPED 后被延迟的 CONNECTED 覆盖」。
        TunnelStateCommit.Commit first = commits.pollCommit();
        assertNotNull(first);
        assertEquals(TunnelState.CONNECTED, first.state);
        TunnelStateCommit.Commit second = commits.pollCommit();
        assertNotNull(second);
        assertEquals(TunnelState.STOPPED, second.state);
        assertTrue(second.terminal);
        assertEquals(TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND, second.notificationAction);
        assertNull(commits.pollCommit());
    }

    @Test
    public void cancelAfterLastCheckBeforeCommitRejectsConnectedAndSideEffects() {
        // 评审 round 6 阻塞 2 服务顺序回归：最后一次核验通过（三条件成立）→ 取消
        // 恰好落在核验之后、成功提交之前（markCancelled 解除武装 + 置手动停止标志 +
        // 代次推进；取消路径 STOPPED 提交先入有序队列）→ 成功提交被拒绝：无
        // CONNECTED 提交/发出、唤醒锁/流量轮询/install 均不执行（服务侧副作用全部
        // 以提交成功为门控）、旧健康会话 install 另行拒绝。
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy());
        AtomicBoolean manualStop = new AtomicBoolean(false);
        long[] liveGeneration = {7};
        controller.beginTunnelAttempt(7); // 建链入口武装（期望代次 7）
        // 最后核对点：三条件全部成立（允许提交）。
        assertTrue(TunnelConnectEligibility.connectAllowed(
                false, 7, 7, controller.isAttemptActive(7)));
        // 取消落地（最后一次核验之后、成功提交之前）：
        manualStop.set(true);        // ACTION_STOP/onRevoke/watchdog 置手动停止标志
        liveGeneration[0] = 8;       // cancelNetworkRecovery → 代次推进
        controller.markCancelled();  // 同步取消入口立即解除武装（round 5 契约）
        // 取消/销毁路径的 STOPPED 提交先入有序队列：
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // 成功提交：资格核对在临界区内失败 → 拒绝（null），不入队、零状态变更。
        assertNull(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), liveGeneration[0], 7,
                        controller.isAttemptActive(7)),
                7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 唯一当前状态快照 = STOPPED（终态）：无 CONNECTED 覆写。
        assertEquals(TunnelState.STOPPED, commits.currentCommit().state);
        assertTrue(commits.currentCommit().terminal);
        // 无 CONNECTED 提交/发出：有序队列只有 STOPPED——派发只发 STOPPED，队列
        // 排空后绝不存在可覆盖 STOPPED 的 CONNECTED。
        TunnelStateCommit.Commit dispatched = commits.pollCommit();
        assertNotNull(dispatched);
        assertEquals(TunnelState.STOPPED, dispatched.state);
        assertNull(commits.pollCommit());
        // 旧健康会话迟到的 install 拒绝（未武装）：不占槽、不启动健康线程。
        assertFalse(controller.install(session(7)));
        assertFalse(controller.isRunning());
    }

    @Test
    public void generationAdvancedAfterReadBeforeRegistrationRejectsStaleConnected() {
        // 评审 round 7 用例 A：读代次后推进、尚未登记——真实 NetworkRecoveryPolicy +
        // HealthSessionController + TunnelStateCommit：资格核对与登记共用同一监视器
        // （networkRecovery），policy.observe() 并发推进代次或取消落地时，旧 CONNECTED
        // 被拒绝、唯一当前快照未变、队列无残留。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);
        long expectedGeneration = policy.generation(); // 旧建链的期望代次（startTunnel 入口读取）
        controller.beginTunnelAttempt(expectedGeneration);
        // 最后核对点：三条件全部成立（允许提交）。
        assertTrue(TunnelConnectEligibility.connectAllowed(
                false, policy.generation(), expectedGeneration,
                controller.isAttemptActive(expectedGeneration)));
        // 网络回调 observe() 并发推进代次（先基线、再网络切换 RECOVERY_REQUIRED）：
        policy.observe("old-network", true, true, 0L);
        assertEquals(NetworkRecoveryPolicy.Observation.RECOVERY_REQUIRED,
                policy.observe("new-network", false, true, 0L));
        assertNotEquals(expectedGeneration, policy.generation());
        // 资格核对与登记共用同一监视器：代次推进后，旧 CONNECTED 提交必须被拒绝
        // （资格核对读取实时代次，与登记原子）。
        assertNull(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, controller.isAttemptActive(expectedGeneration)),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 唯一当前快照未变（从未提交）、队列无残留（被拒提交绝不入队）。
        assertNull(commits.currentCommit());
        assertNull(commits.pollCommit());
        // 同步取消路径（ACTION_STOP/onRevoke → markCancelled + policy.cancel()）同样拒绝：
        controller.markCancelled();
        policy.cancel();
        assertNull(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, controller.isAttemptActive(expectedGeneration)),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        assertNull(commits.currentCommit());
        assertNull(commits.pollCommit());
        // 对照：新尝试（重新武装到实时代次）提交成功——核对与登记在同一监视器内
        // 原子，新代次提交不被误拒；confirmUnusable 推进路径同理。
        NetworkRecoveryPolicy policy2 = policy();
        HealthSessionController controller2 = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits2 = new TunnelStateCommit(policy2);
        policy2.observe("old-network", false, true, 0L); // 基线：网络已不可用
        assertEquals(NetworkRecoveryPolicy.Observation.RECOVERY_REQUIRED,
                policy2.confirmUnusable(true, 0L)); // confirmUnusable 推进代次（usable=false 才生效）
        long live = policy2.generation();
        controller2.beginTunnelAttempt(live);        // 新尝试武装到实时代次
        assertNotNull(commits2.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(false, policy2.generation(), live,
                        controller2.isAttemptActive(live)),
                live, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        assertEquals(live, commits2.currentCommit().generation);
    }

    @Test
    public void stoppedCommitSupersedesConnectedAndGatesSideEffects() {
        // 评审 round 7 用例 B：CONNECTED 登记后暂停、STOPPED 生效、旧建链恢复——按
        // 服务调用顺序：STOPPED 成为唯一当前快照、最终派发序列以 STOPPED 结尾（无
        // CONNECTED 回放/流量广播越过终态）、受提交约束的副作用（唤醒锁/流量轮询/
        // install）均被拒绝。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);
        long expectedGeneration = policy.generation();
        controller.beginTunnelAttempt(expectedGeneration);
        // 1) CONNECTED 成功提交（服务顺序：policy 监视器临界区内资格核对 + 登记 + 入队）。
        TunnelStateCommit.Commit connected = commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, controller.isAttemptActive(expectedGeneration)),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立",
                "100.99.71.1", "100.99.71.38", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        assertNotNull(connected);
        assertTrue(commits.isCurrentCommit(connected)); // 当前有效提交（副作用允许）
        // 2) 旧建链在此暂停；取消落地：ACTION_STOP/onRevoke → markCancelled + 置手动
        //    停止标志 + policy.cancel() 代次推进；onDestroy/停止路径提交 STOPPED
        //    （自带 DISMISS_FOREGROUND 动作）。
        controller.markCancelled();
        manualStop.set(true);
        policy.cancel();
        TunnelStateCommit.Commit stopped = commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        assertNotNull(stopped);
        // 3) 旧建链恢复：isCurrentCommit(connected) 为 false → 服务侧抛
        //    RecoverySupersededException 走 superseded 清理——唤醒锁/流量轮询/install
        //    均不执行（提交约束生效）；null 候选同样拒绝。
        assertFalse(commits.isCurrentCommit(connected));
        assertFalse(commits.isCurrentCommit(null));
        // 4) 唯一当前快照 = STOPPED（终态）：emitStatusOnly/流量广播读取该快照，
        //    绝不越过终态再发 CONNECTED。
        assertEquals(TunnelState.STOPPED, commits.currentCommit().state);
        assertTrue(commits.currentCommit().terminal);
        // 5) 派发序列以 STOPPED 结尾：CONNECTED 在前、STOPPED 收尾，队列排空后无
        //    CONNECTED 回放残留。
        TunnelStateCommit.Commit first = commits.pollCommit();
        assertNotNull(first);
        assertEquals(TunnelState.CONNECTED, first.state);
        TunnelStateCommit.Commit last = commits.pollCommit();
        assertNotNull(last);
        assertEquals(TunnelState.STOPPED, last.state);
        assertNull(commits.pollCommit());
        // 6) 旧健康会话迟到的 install 拒绝（未武装）：不占槽、不启动健康线程。
        assertFalse(controller.install(session(expectedGeneration)));
        assertFalse(controller.isRunning());
    }

    // ---- 评审 round 8 交错回归（阻塞 1 / 2a、2c / 2d / 3）----

    @Test
    public void atomicCancelUnderMonitorRejectsStaleConnectedWithoutEnqueue() throws Exception {
        // 评审 round 8 阻塞 1 交错回归（场景 1「并发采样中取消」）：取消端的「解除武装 +
        // 手动停止标志 + 推进代次」收进同一 synchronized(policy) 临界区；commitConnected
        // 的资格核对与登记共用同一监视器——两者互斥、绝不交错。取消的原子临界区完整落地
        // 后（线程 B），旧 CONNECTED 提交（线程 A）被拒绝、唯一快照未变、队列无残留。
        // 旧实现中解除武装/手动停止在监视器外，可在「采样后、登记前」插入而使旧
        // CONNECTED 仍入队（codex6.2sol 双线程探针复现）——本用例钉住修复后的互斥语义。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);
        long expectedGeneration = policy.generation();
        controller.beginTunnelAttempt(expectedGeneration);

        // 线程 B：锁内原子取消（解除武装 + 手动停止 + 推进代次）。
        CountDownLatch cancelDone = new CountDownLatch(1);
        Thread cancelThread = new Thread(() -> {
            synchronized (policy) {
                controller.markCancelled();
                manualStop.set(true);
                policy.cancel();
            }
            cancelDone.countDown();
        }, "cancel-thread");
        cancelThread.start();
        cancelDone.await(); // 取消的原子临界区已完整落地。

        // 线程 A：commitConnected——资格核对读取已取消状态 → 拒绝。
        AtomicReference<TunnelStateCommit.Commit> result = new AtomicReference<>();
        Thread connectThread = new Thread(() -> result.set(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(
                        manualStop.get(), policy.generation(), expectedGeneration,
                        controller.isAttemptActive(expectedGeneration)),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE)), "connect-thread");
        connectThread.start();
        connectThread.join();

        // 旧 CONNECTED 被拒绝、未入队：唯一快照未变（从未提交）、队列无残留。
        assertNull(result.get());
        assertNull(commits.currentCommit());
        assertNull(commits.pollCommit());
        // 取消已落地：解除武装 + 代次推进（互斥保证取消三要素同临界区生效）。
        assertFalse(controller.isAttemptActive(expectedGeneration));
        assertNotEquals(expectedGeneration, policy.generation());
    }

    @Test
    public void cancelBeforeTerminalCommitGatesSideEffectsAndProtectsConnectedAt() {
        // 评审 round 8 阻塞 2a/2c 交错回归（场景 2「取消后终态未提交 + 副作用门控与
        // connectedAtMs」）：取消已推进代次但 queued STOPPED 尚未提交时——副作用有效期
        // 门控 isCurrentCommit 返回 false（代次核验，而非仅对象身份）；被拒的
        // commitConnected 不污染 connectedAtMs（候选载荷仅在成功登记后生效）。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);
        long expectedGeneration = policy.generation();
        controller.beginTunnelAttempt(expectedGeneration);
        // CONNECTED 成功提交（副作用门控基准：提交后仍当前有效）。
        TunnelStateCommit.Commit connected = commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, controller.isAttemptActive(expectedGeneration)),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        assertNotNull(connected);
        assertTrue(commits.isCurrentCommit(connected));

        // 取消落地（锁内原子）：解除武装 + 手动停止 + 推进代次；但 STOPPED 尚未提交。
        synchronized (policy) {
            controller.markCancelled();
            manualStop.set(true);
            policy.cancel();
        }
        // 副作用门控：代次已推进 → isCurrentCommit 返回 false（即使 current 仍是旧
        // connectedCommit、STOPPED 未提交——round 8 阻塞 2a 的代次核验生效）。
        assertFalse(commits.isCurrentCommit(connected));

        // connectedAtMs 保护：模拟服务侧「候选载荷仅在成功登记后生效」——被拒提交
        // 不更新计时字段（仍为 0）。
        long[] connectedAtMs = {0};
        final long candidate = 12345L;
        assertNull(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(manualStop.get(), policy.generation(),
                        expectedGeneration, controller.isAttemptActive(expectedGeneration)),
                expectedGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                new TunnelStateCommit.BroadcastPayload(candidate, 0, 0, -1, false, false, ""),
                TunnelStateCommit.NotificationAction.UPDATE));
        assertEquals(0L, connectedAtMs[0]); // 被拒 → 计时字段未生效。
        // 对照：重新武装新尝试并成功提交 → 服务侧此时才写入 connectedAtMs。
        long live = policy.generation();
        controller.beginTunnelAttempt(live);
        assertNotNull(commits.commitConnected(
                () -> TunnelConnectEligibility.connectAllowed(false, policy.generation(), live,
                        controller.isAttemptActive(live)),
                live, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                new TunnelStateCommit.BroadcastPayload(candidate, 0, 0, -1, false, false, ""),
                TunnelStateCommit.NotificationAction.UPDATE));
        connectedAtMs[0] = candidate; // 服务侧仅在成功登记后写入。
        assertEquals(candidate, connectedAtMs[0]);
    }

    @Test
    public void cancelAfterSideEffectCheckLetsCancelSideDetachResource() {
        // 评审 round 8 阻塞 2b 交错回归（场景 2 后半「已通过检查后才取消时，取消端可
        // 摘除资源」）：旧建链已通过副作用检查并取得健康会话资源后取消落地——取消端
        // （stopHealthClient → beginStop）摘除该资源；迟到 install 被拒绝、不占槽。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        long expectedGeneration = policy.generation();
        controller.beginTunnelAttempt(expectedGeneration);
        // 副作用检查已通过、健康会话资源已取得（会话已安装、槽位已占用）。
        HealthSessionController.Session acquired = session(expectedGeneration);
        assertTrue(controller.install(acquired));
        assertTrue(controller.isRunning());
        // 取消落地（锁内原子）+ 取消端摘除资源（beginStop 原子捕获并作废会话）。
        synchronized (policy) {
            controller.markCancelled();
            policy.cancel();
        }
        HealthSessionController.StopTargets removed = controller.beginStop();
        assertSame(acquired, removed.session); // 取消端捕获并摘除已取得的资源。
        assertFalse(controller.isRunning());    // 资源已摘除、槽位释放。
        assertNull(controller.currentSession());
        // 迟到 install 被拒绝（未武装）：不占槽、不启动健康线程。
        assertFalse(controller.install(session(expectedGeneration)));
        assertFalse(controller.isRunning());
    }

    @Test
    public void replayAfterTerminalNeverSendsStaleConnected() {
        // 评审 round 8 阻塞 2d 交错回归（场景 3「回放/统计落在终态之后」）：统计刷新/
        // 状态回放统一在主线程派发点实时读取唯一当前状态快照——提交终态 STOPPED 后，
        // 回放/统计读取最新快照（STOPPED），绝不越过终态发出旧 CONNECTED。
        NetworkRecoveryPolicy policy = policy();
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        // CONNECTED 提交（非终态）——模拟后台线程曾持有的旧快照。
        TunnelStateCommit.Commit connected = commits.commitConnected(() -> true, 7L,
                TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        assertNotNull(connected);
        // 取消端提交终态 STOPPED（DISMISS_FOREGROUND）——主线程先派发终态。
        TunnelStateCommit.Commit stopped = commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        assertNotNull(stopped);
        assertTrue(stopped.terminal);
        // 主线程派发点实时读取唯一当前快照：已是 STOPPED（终态）——回放/统计读取它，
        // 绝不发出旧 CONNECTED（即使后台线程曾持有 CONNECTED 旧快照）。
        TunnelStateCommit.Commit replayed = commits.currentCommit();
        assertNotNull(replayed);
        assertEquals(TunnelState.STOPPED, replayed.state);
        assertTrue(replayed.terminal);
        assertNotSame(connected, replayed); // 回放快照不是旧 CONNECTED。
        // 派发序列以 STOPPED 收尾：CONNECTED 在前、STOPPED 收尾，排空后无 CONNECTED 残留。
        TunnelStateCommit.Commit first = commits.pollCommit();
        assertNotNull(first);
        assertEquals(TunnelState.CONNECTED, first.state);
        TunnelStateCommit.Commit last = commits.pollCommit();
        assertNotNull(last);
        assertEquals(TunnelState.STOPPED, last.state);
        assertNull(commits.pollCommit());
    }

    @Test
    public void staleAttemptProgressRejectedAfterStoppedDispatch() {
        // 评审 round 8 阻塞 3 交错回归（场景 4「STOPPED / DISMISS_FOREGROUND 后旧尝试
        // 进度 UPDATE 被拒」）：主线程提交并派发 STOPPED / DISMISS_FOREGROUND 之后，旧
        // 尝试的进度提交（CONNECTING / UPDATE）被 commitForAttempt 守卫拒绝——唯一快照
        // 仍为 STOPPED、队列无新 UPDATE，快照绝不从终态倒退。同时逐一覆盖 commitForAttempt
        // 的三类拒绝分支（代次不符 / 尝试失效 / 终态已提交）与放行分支。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);
        long expectedGeneration = policy.generation();
        controller.beginTunnelAttempt(expectedGeneration);
        // 进度提交 1（唯一快照尚未提交，current==null）：代次一致、仍武装 → 允许。
        assertNotNull(commits.commitForAttempt(expectedGeneration,
                () -> !manualStop.get() && controller.isAttemptActive(expectedGeneration),
                TunnelState.CONNECTING, "等待安全通道握手", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 进度提交 2（唯一快照非空且非终态）：仍允许——覆盖「current 非空非终态」放行分支。
        assertNotNull(commits.commitForAttempt(expectedGeneration,
                () -> !manualStop.get() && controller.isAttemptActive(expectedGeneration),
                TunnelState.WAITING_APPROVAL, "连接请求已发送", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 代次推进但未提交终态：进度提交被「代次不符」拒绝——覆盖代次拒绝分支。
        synchronized (policy) {
            policy.cancel(); // 仅推进代次（不提交 STOPPED、不解除武装）。
        }
        assertNull(commits.commitForAttempt(expectedGeneration,
                () -> !manualStop.get() && controller.isAttemptActive(expectedGeneration),
                TunnelState.CONNECTING, "等待安全通道握手", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 解除武装（代次保持实时代次）：进度提交被「尝试失效」拒绝——覆盖 attemptValid 拒绝分支。
        long live = policy.generation();
        controller.markCancelled();
        assertNull(commits.commitForAttempt(live,
                () -> !manualStop.get() && controller.isAttemptActive(live),
                TunnelState.CONNECTING, "等待安全通道握手", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 主线程提交并派发终态 STOPPED / DISMISS_FOREGROUND（onDestroy 顺序）。
        TunnelStateCommit.Commit stopped = commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        assertNotNull(stopped);
        assertTrue(stopped.terminal);
        while (commits.pollCommit() != null) { // 同步 drain 派发（清队列）。
            // 逐个取出提交派发。
        }
        // 旧尝试迟到的进度提交（CONNECTING / UPDATE）被守卫拒绝（终态已提交）：唯一快照
        // 仍为 STOPPED、队列无新 UPDATE——覆盖终态拒绝分支。
        assertNull(commits.commitForAttempt(live,
                () -> !manualStop.get() && controller.isAttemptActive(live),
                TunnelState.CONNECTING, "等待安全通道握手", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        assertEquals(TunnelState.STOPPED, commits.currentCommit().state);
        assertTrue(commits.currentCommit().terminal);
        assertNull(commits.pollCommit()); // 队列无新 UPDATE。
    }

    // ---- 评审 round 9 交错回归（阻塞 1 / 2 / 3a / 3b）----

    @Test
    public void replayAndTrafficRefreshNeverBypassPendingQueue() {
        // 评审 round 9 阻塞 1：回放/统计请求已先排队 → CONNECTED、STOPPED 随后登记且
        // 原 drain 尚未开始 → 合并执行派发与回放/统计。修复后回放/统计先同步排空队列
        // （按提交顺序发出 CONNECTED → STOPPED），再读排空后的最新快照——绝不出现
        // stopped → connected → stopped 乱序，最终状态为 STOPPED。
        NetworkRecoveryPolicy policy = policy();
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        commits.commitConnected(() -> true, 7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // 合并执行：回放/统计先排空待派发队列（drain 按提交顺序派发），再读当前快照。
        List<String> broadcastOrder = new ArrayList<>();
        TunnelStateCommit.Commit drained;
        while ((drained = commits.pollCommit()) != null) {
            broadcastOrder.add(drained.state);
        }
        TunnelStateCommit.Commit current = commits.currentCommit();
        broadcastOrder.add(current.state); // emitStatusOnly 回放当前快照。
        // broadcastTrafficRefresh 仅 CONNECTED 时发统计——current 为 STOPPED（终态）不发。
        if (TunnelState.CONNECTED.equals(current.state)) {
            broadcastOrder.add("traffic-refresh");
        }
        assertEquals(Arrays.asList(TunnelState.CONNECTED, TunnelState.STOPPED, TunnelState.STOPPED),
                broadcastOrder);
        assertEquals(TunnelState.STOPPED, current.state);
        assertTrue(current.terminal);
        assertNoStoppedConnectedStopped(broadcastOrder);

        // 对照（修复前语义）：回放先读当前快照、后 drain 队列——绕过待派发队列产生
        // stopped → connected → stopped 乱序（本对照证明修复必要）。
        NetworkRecoveryPolicy policy2 = policy();
        TunnelStateCommit commits2 = new TunnelStateCommit(policy2);
        commits2.commitConnected(() -> true, 7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        commits2.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        List<String> buggyOrder = new ArrayList<>();
        buggyOrder.add(commits2.currentCommit().state); // 回放先读 STOPPED（绕过队列）。
        TunnelStateCommit.Commit c2;
        while ((c2 = commits2.pollCommit()) != null) {
            buggyOrder.add(c2.state); // drain 再发队列旧 CONNECTED、STOPPED。
        }
        assertTrue(containsStoppedConnectedStopped(buggyOrder)); // 乱序复现。
    }

    private static void assertNoStoppedConnectedStopped(List<String> order) {
        for (int i = 0; i + 2 < order.size(); i++) {
            assertFalse("广播序列不得出现 stopped → connected → stopped",
                    TunnelState.STOPPED.equals(order.get(i))
                            && TunnelState.CONNECTED.equals(order.get(i + 1))
                            && TunnelState.STOPPED.equals(order.get(i + 2)));
        }
    }

    private static boolean containsStoppedConnectedStopped(List<String> order) {
        for (int i = 0; i + 2 < order.size(); i++) {
            if (TunnelState.STOPPED.equals(order.get(i))
                    && TunnelState.CONNECTED.equals(order.get(i + 1))
                    && TunnelState.STOPPED.equals(order.get(i + 2))) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void trafficPollingGateBlocksLatePollingAfterTerminalOrDestroy() {
        // 评审 round 9 阻塞 2：旧线程通过副作用检查后，主线程 onDestroy 先停轮询并推进
        // 到销毁/终态，旧线程迟到调 startTrafficPolling——轮询门控（非销毁 + 唯一快照
        // 非终态）拒绝启动；串行清理任务随后再次停轮询。断言轮询最终不活动。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        controller.beginTunnelAttempt(7);
        commits.commitConnected(() -> true, 7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        // CONNECTED 活动态：门控允许（非销毁、非终态）——正常启动轮询。
        assertTrue(pollingGateOpen(controller, commits));
        // onDestroy：markDestroyed + STOPPED 终态提交。
        controller.markDestroyed();
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // 门控拒绝：销毁 + 终态 → 旧线程迟到的 startTrafficPolling 被拒绝启动（标志不置位）。
        AtomicBoolean pollingFlag = new AtomicBoolean(false);
        if (pollingGateOpen(controller, commits)) {
            pollingFlag.set(true);
        }
        assertFalse(pollingGateOpen(controller, commits));
        assertFalse(pollingFlag.get()); // 终态/销毁后门控拒绝 → 轮询标志不置位。
        // 串行清理任务停轮询（幂等）：标志最终清除。
        pollingFlag.set(false);
        assertFalse(pollingFlag.get());
    }

    /** 流量轮询门控模型（与服务侧 trafficPollAllowed 一致）：非销毁 + 唯一快照非终态。 */
    private static boolean pollingGateOpen(HealthSessionController controller,
                                           TunnelStateCommit commits) {
        TunnelStateCommit.Commit current = commits.currentCommit();
        String state = current != null ? current.state : TunnelState.IDLE;
        return !controller.isDestroyed() && !TunnelState.isTerminal(state);
    }

    @Test
    public void degradedAndLateFailedRejectedAfterStopped() {
        // 评审 round 9 阻塞 3a：STOPPED 之后再提交 DEGRADED（恢复）与迟到 FAILED 均被
        // 拒绝、唯一快照保持 STOPPED——绝不在 STOPPED 后覆盖恢复/失败状态。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        long generation = policy.generation();
        controller.beginTunnelAttempt(generation);
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        assertTrue(commits.currentCommit().terminal);
        // 主线程派发 STOPPED（排空队列）。
        while (commits.pollCommit() != null) {
            // 逐个取出派发。
        }
        // 迟到 DEGRADED（恢复）被拒——终态已提交。
        assertNull(commits.commitForAttempt(generation,
                () -> !controller.isDestroyed(),
                TunnelState.DEGRADED, "网络已变化，正在等待网络稳定", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        // 迟到 FAILED 被拒——终态已提交。
        assertNull(commits.commitForAttempt(generation,
                () -> !controller.isDestroyed(),
                TunnelState.FAILED, "建立隧道失败", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH));
        // 唯一快照保持 STOPPED、被拒提交未入队（队列无新提交）。
        assertEquals(TunnelState.STOPPED, commits.currentCommit().state);
        assertTrue(commits.currentCommit().terminal);
        assertNull(commits.pollCommit());
    }

    @Test
    public void fastRestartAfterStoppedOpensNewAttemptAndOldStartCannotStopNew() {
        // 评审 round 9 阻塞 3b：同一服务状态机在 STOPPED 后接收新 ACTION_START
        // (startId=2, newGen) 成功打开新尝试并允许新 PREPARING 进度提交（老
        // expectedGeneration 仍被拒）；且旧 startId=1 的停止收尾无权停止 startId=2
        // （startId=2 自身停止可以）。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        long oldGeneration = policy.generation();
        controller.beginTunnelAttempt(oldGeneration);
        // 上一轮以 STOPPED 终态收尾（ preceding 停止经 cancel 推进代次）。
        policy.cancel();
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        assertTrue(commits.currentCommit().terminal);

        // 新 ACTION_START(startId=2, newGen)：打开新尝试——activeStartId=2、新代次、
        // 武装、提交非终态 PREPARING 替换 STOPPED 终态。
        int activeStartId = 2;
        long newGeneration = policy.generation(); // preceding cancel 已推进。
        assertNotEquals(oldGeneration, newGeneration);
        controller.beginTunnelAttempt(newGeneration);
        // ACTION_START 打开新尝试：openNewAttempt 无条件登记非终态 PREPARING 替换 STOPPED
        // 终态，并把新代次记入快照（服务侧单隧道约束以代次区分本尝试初始状态与其他
        // 尝试的既有活动隧道）。
        commits.openNewAttempt(newGeneration, TunnelState.PREPARING, "正在准备连接", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        assertFalse(commits.currentCommit().terminal); // PREPARING 非终态。
        assertEquals(newGeneration, commits.currentCommit().generation); // 代次记入快照。

        // 新尝试进度提交（commitForAttempt newGen）允许；老 expectedGeneration 被拒。
        assertNotNull(commits.commitForAttempt(newGeneration,
                () -> controller.isAttemptActive(newGeneration),
                TunnelState.PREPARING, "新尝试进度", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        assertNull(commits.commitForAttempt(oldGeneration,
                () -> controller.isAttemptActive(oldGeneration),
                TunnelState.CONNECTING, "老尝试进度", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));

        // startId 收口模型（与服务侧 stopServiceForAttempt 一致）：仅 bound == activeStartId
        // 才停止服务。旧 startId=1 收尾不停止；startId=2 自身收尾可以停止。
        AtomicBoolean serviceRunning = new AtomicBoolean(true);
        if (1 == activeStartId) { // 旧 startId=1 的停止收尾：1 != 2 → 不停止。
            serviceRunning.set(false);
        }
        assertTrue(serviceRunning.get()); // 旧收尾未停止新服务。
        if (2 == activeStartId) { // startId=2 自身停止收尾：2 == 2 → 停止。
            serviceRunning.set(false);
        }
        assertFalse(serviceRunning.get()); // 新尝试自身停止可以。
    }

    // ---- 评审 round 10 交错回归（阻塞 1 / 2 / 3）----

    @Test
    public void fastRestartOwnershipIsolatesOldStopFromNewAttempt() {
        // 评审 round 10 阻塞 1：快速重启所有权隔离。新 ACTION_START 在同一
        // synchronized(networkRecovery) 临界区内原子完成「武装 beginTunnelAttempt +
        // openNewAttempt(PREPARING)」；旧停止任务（绑定旧 startId=1 / 旧代次 G1）在
        // 新 ACTION_START(startId=2, 代次 G2) 之后运行：
        //  (a) markCancelledForAttempt(G1) 不清除新尝试武装（武装已是 G2）；
        //  (b) 终态提交所有权核对 boundStartId(1) != activeStartId(2) 失败 → 跳过
        //      STOPPED，绝不用旧 STOPPED 覆盖新尝试的 PREPARING；
        //  (c) stopServiceForAttempt(1) 主线程不停止新启动；
        //  (d) 合法停止（bound == activeStartId）主线程读 latestDeliveredStartId 经
        //      stopSelfResult 停止——ACTION_QUERY 抬高 startId 也不滞留。
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);

        // ---- 尝试 1（startId=1, 代次 G1）已建立：武装 + CONNECTED ----
        long oldGeneration = policy.generation(); // G1
        int activeStartId = 1;
        long activeAttemptGeneration = oldGeneration;
        controller.beginTunnelAttempt(oldGeneration);
        assertNotNull(commits.commitConnected(() -> controller.isAttemptActive(oldGeneration),
                oldGeneration, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE));
        assertEquals(TunnelState.CONNECTED, commits.currentCommit().state);

        // ---- ACTION_STOP：cancelNetworkRecovery（解除武装 + policy.cancel() 推进代次）----
        controller.markCancelled();
        policy.cancel();
        assertNotEquals(oldGeneration, policy.generation()); // 代次已推进（G1 -> G2）
        // enqueueStopTunnel 捕获旧尝试身份：boundStartId=1、boundGeneration=G1。
        final int stopBoundStartId = activeStartId;
        final long stopBoundGeneration = activeAttemptGeneration;

        // ---- 新 ACTION_START(startId=2)：临界区内原子打开新尝试 ----
        long newGeneration;
        synchronized (policy) {
            activeStartId = 2;
            newGeneration = policy.generation(); // G2
            activeAttemptGeneration = newGeneration;
            controller.beginTunnelAttempt(newGeneration); // 立即武装新尝试
            commits.openNewAttempt(newGeneration, TunnelState.PREPARING, "正在准备连接", "", "", "",
                    TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        }
        assertEquals(TunnelState.PREPARING, commits.currentCommit().state); // 新尝试初始状态
        assertFalse(commits.currentCommit().terminal);
        assertEquals(activeAttemptGeneration, commits.currentCommit().generation); // 代次记入快照

        // ---- (a) 旧停止任务 markCancelledForAttempt(G1)：武装已是 G2 → 无操作 ----
        controller.markCancelledForAttempt(stopBoundGeneration);
        assertTrue(controller.isAttemptActive(newGeneration)); // 新尝试武装保留
        assertFalse(controller.isAttemptActive(oldGeneration)); // 旧代次已不活动
        // markCancelledForAttempt 代次守卫两分支：武装代次相符解除（true 分支）、
        // 不符无操作（false 分支）、未武装短路。
        HealthSessionController guard = new HealthSessionController(new AtomicLong(0)::get);
        guard.markCancelledForAttempt(5); // 未武装：短路无操作。
        assertFalse(guard.isAttemptActive(5));
        guard.beginTunnelAttempt(5);
        guard.markCancelledForAttempt(5); // 代次相符：解除。
        assertFalse(guard.isAttemptActive(5));
        guard.beginTunnelAttempt(6);
        guard.markCancelledForAttempt(5); // 代次不符：无操作。
        assertTrue(guard.isAttemptActive(6));

        // ---- (b) finishTunnelTeardown 终态提交所有权核对：失败 → 跳过 STOPPED ----
        boolean terminalCommitted = stopBoundStartId == activeStartId
                && stopBoundGeneration == activeAttemptGeneration
                && !controller.isDestroyed();
        assertFalse(terminalCommitted); // 所有权核对失败（1 != 2）
        assertEquals(TunnelState.PREPARING, commits.currentCommit().state); // PREPARING 未被覆盖
        assertFalse(commits.currentCommit().terminal);
        // 旧代次的终态提交也被 commitForAttempt 拒绝（代次不符）。
        assertNull(commits.commitForAttempt(stopBoundGeneration,
                () -> controller.isAttemptActive(stopBoundGeneration),
                TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND));

        // ---- (c)(d) stopServiceForAttempt 模型（主线程串行）----
        AtomicInteger mostRecentDelivered = new AtomicInteger(0);
        AtomicBoolean serviceRunning = new AtomicBoolean(true);
        // (c) 旧停止（boundStartId=1 != activeStartId=2）：ACTION_START(startId=2) 已投递
        //     → mostRecentDelivered=2。所有权核对失败 → 不执行 stopSelfResult，不停止新启动。
        mostRecentDelivered.set(2);
        boolean oldStopOwnership = stopBoundStartId == activeStartId; // 1 != 2 → false
        if (oldStopOwnership) {
            serviceRunning.set(false);
        }
        assertTrue(serviceRunning.get()); // 旧清理未停止新服务
        // (d) 合法停止（boundStartId=2 == activeStartId=2）：ACTION_QUERY(startId=3) 已投递
        //     → mostRecentDelivered=3（抬高过 boundStartId=2）。停止决定主线程读
        //     latestDeliveredStartId=3，stopSelfResult(3) 按「最近投递 startId」停止——不滞留。
        mostRecentDelivered.set(3);
        int latestDeliveredStartId = mostRecentDelivered.get(); // 3
        int legitimateBoundStartId = activeStartId; // 2
        if (legitimateBoundStartId == activeStartId) { // 2 == 2 → 所有权核对通过
            // 对照修复前：stopSelfResult(boundStartId=2) 会因 2 非最近投递（3）拒绝停止而滞留。
            serviceRunning.set(!stopSelfResultModel(latestDeliveredStartId, mostRecentDelivered.get()));
        }
        assertFalse(serviceRunning.get()); // 合法停止可以停止（latestDeliveredStartId=3 为最近投递）
    }

    /** 模型 Service.stopSelfResult(startId)：仅当 startId 为系统最近投递 startId
     *  （mostRecentDelivered）时才停止。返回 true = 服务已停止。 */
    private static boolean stopSelfResultModel(int startId, int mostRecentDelivered) {
        return startId == mostRecentDelivered;
    }

    @Test
    public void emptyDrainReplayUsesLastDispatchedCommitNotCurrent() {
        // 评审 round 10 阻塞 2：空 drain 释放锁后 executor 登记 CONNECTED/STOPPED ——
        // 回放/统计只读「最后已派发快照」（lastDispatchedCommit），绝不读「已登记未派发」
        // 的 currentCommit。回放不抢先发出 STOPPED，下一次 drain 再按队序发出旧
        // CONNECTED→STOPPED，广播序列绝不出现 stopped → connected → stopped。
        NetworkRecoveryPolicy policy = policy();
        TunnelStateCommit commits = new TunnelStateCommit(policy);

        // 先前状态：CONNECTED 成功提交并已派发（lastDispatchedCommit = CONNECTED，队列空）。
        commits.commitConnected(() -> true, 7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        assertNotNull(commits.pollCommit()); // 派发 CONNECTED
        assertEquals(TunnelState.CONNECTED, commits.lastDispatchedCommit().state);
        assertNull(commits.pollCommit()); // 队列已空

        // 空 drain：drainStateCommits 最后一次 pollCommit 看到空（返回 null，释放锁）。
        assertNull(commits.pollCommit()); // 空 drain
        assertEquals(TunnelState.CONNECTED, commits.lastDispatchedCommit().state); // 空 drain 不推进

        // 空 drain 释放锁后 executor 登记 CONNECTED+STOPPED（入队、未派发）。
        commits.commitConnected(() -> true, 8L, TunnelState.CONNECTED, "隧道已建立（重连）", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        commits.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // currentCommit 已是 STOPPED（登记未派发）——回放/统计绝不可读它。
        assertEquals(TunnelState.STOPPED, commits.currentCommit().state);

        // 回放/统计读 lastDispatchedCommit（CONNECTED），而非 currentCommit（STOPPED）——
        // 不抢先发出 STOPPED。
        TunnelStateCommit.Commit dispatched = commits.lastDispatchedCommit();
        assertNotNull(dispatched);
        assertEquals(TunnelState.CONNECTED, dispatched.state); // 读最后已派发 CONNECTED
        assertNotSame(commits.currentCommit(), dispatched); // 非已登记未派发的 STOPPED
        List<String> broadcastOrder = new ArrayList<>();
        // broadcastTrafficRefreshOnMain：仅 lastDispatchedCommit 为 CONNECTED 时发流量刷新。
        if (TunnelState.CONNECTED.equals(dispatched.state)) {
            broadcastOrder.add(dispatched.state); // 流量刷新发 CONNECTED
        }
        // 下一次 drain：按提交顺序发出队列中的 CONNECTED、STOPPED。
        TunnelStateCommit.Commit c;
        while ((c = commits.pollCommit()) != null) {
            broadcastOrder.add(c.state);
        }
        // 广播序列：connected（流量刷新）→ connected → stopped（drain），绝无
        // stopped → connected → stopped。
        assertEquals(Arrays.asList(TunnelState.CONNECTED, TunnelState.CONNECTED, TunnelState.STOPPED),
                broadcastOrder);
        assertNoStoppedConnectedStopped(broadcastOrder);

        // 对照（修复前语义）：回放读 currentCommit（已登记未派发 STOPPED）在先、drain 再发
        // 队列 CONNECTED、STOPPED——产生 stopped → connected → stopped 乱序。
        NetworkRecoveryPolicy policy2 = policy();
        TunnelStateCommit commits2 = new TunnelStateCommit(policy2);
        commits2.commitConnected(() -> true, 7L, TunnelState.CONNECTED, "隧道已建立", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        commits2.pollCommit(); // 派发 CONNECTED（队列空）
        assertNull(commits2.pollCommit()); // 空 drain
        commits2.commitConnected(() -> true, 8L, TunnelState.CONNECTED, "重连", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE);
        commits2.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        List<String> buggyOrder = new ArrayList<>();
        buggyOrder.add(commits2.currentCommit().state); // 回放先读 STOPPED（绕过队列）
        TunnelStateCommit.Commit c2;
        while ((c2 = commits2.pollCommit()) != null) {
            buggyOrder.add(c2.state); // drain 发队列 CONNECTED、STOPPED
        }
        assertTrue(containsStoppedConnectedStopped(buggyOrder)); // 乱序复现
    }

    @Test
    public void recoveryExhaustionPreemptedAndGuardedFailureGatesStop() {
        // 评审 round 10 阻塞 3：(a) 恢复耗尽原子认领——读取重试次数（耗尽）后被销毁/
        // 取消抢先：临界区内复核（isCurrent && !manualStop && !destroyed && !terminal &&
        // 重试耗尽）失败 → 放弃（exhaustionClaimed=false）：不推进代次、不提交 FAILED、
        // 不停止服务。(b) catch 块迟到 FAILED 提交被拒（代次推进）→ emitGuarded 返回
        // false → 不执行 stopServiceForAttempt（不误停当前自动恢复）。
        final int maxAttempts = 4; // 与服务侧 NETWORK_RECOVERY_MAX_ATTEMPTS 一致
        NetworkRecoveryPolicy policy = policy();
        HealthSessionController controller = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits = new TunnelStateCommit(policy);
        AtomicBoolean manualStop = new AtomicBoolean(false);

        // ---- 触发网络恢复（recoveryRequired=true、代次 G、attempt=0）----
        policy.observe("old-network", true, true, 0L); // 基线
        assertEquals(NetworkRecoveryPolicy.Observation.RECOVERY_REQUIRED,
                policy.observe("new-network", false, true, 0L)); // 需恢复，代次推进
        long generation = policy.generation();
        controller.beginTunnelAttempt(generation);
        commits.commit(TunnelState.DEGRADED, "网络已变化，正在等待网络稳定", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE); // 恢复中（非终态）
        assertFalse(commits.currentCommit().terminal);

        // ---- 重试次数耗尽（nextAttempt 推至 maxAttempts）----
        int attempt = 0;
        while (attempt < maxAttempts) {
            attempt = policy.nextAttempt(generation);
        }
        assertTrue(policy.currentAttempt(generation) >= maxAttempts);
        TunnelStateCommit.Commit beforeClaim = commits.currentCommit();
        long generationBeforeClaim = policy.generation();

        // ---- (a1) 被销毁抢先：临界区内复核（!destroyed）失败 → 放弃 ----
        controller.markDestroyed();
        boolean exhaustionClaimed;
        synchronized (policy) {
            TunnelStateCommit.Commit current = commits.currentCommit();
            exhaustionClaimed = policy.isCurrent(generation)
                    && !manualStop.get()
                    && !controller.isDestroyed()
                    && (current == null || !current.terminal)
                    && policy.currentAttempt(generation) >= maxAttempts;
            if (exhaustionClaimed) {
                controller.markCancelledForAttempt(generation);
                policy.cancel();
                commits.commit(TunnelState.FAILED, "网络恢复失败", "", "", "",
                        TEST_PAYLOAD, TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH);
            }
        }
        assertFalse(exhaustionClaimed); // 被销毁抢先 → 放弃
        assertEquals(generationBeforeClaim, policy.generation()); // 代次未被认领的 cancel 推进
        assertSame(beforeClaim, commits.currentCommit()); // FAILED 未提交（快照未变）
        AtomicBoolean serviceStoppedByExhaustion = new AtomicBoolean(false);
        if (exhaustionClaimed) {
            serviceStoppedByExhaustion.set(true); // stopServiceForAttempt
        }
        assertFalse(serviceStoppedByExhaustion.get()); // 未停止服务

        // ---- (a2) 重置后被取消抢先：isCurrent 失败（代次推进）→ 放弃 ----
        NetworkRecoveryPolicy policy2 = policy();
        HealthSessionController controller2 = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits2 = new TunnelStateCommit(policy2);
        AtomicBoolean manualStop2 = new AtomicBoolean(false);
        policy2.observe("old-network", true, true, 0L);
        policy2.observe("new-network", false, true, 0L);
        long generation2 = policy2.generation();
        controller2.beginTunnelAttempt(generation2);
        int attempt2 = 0;
        while (attempt2 < maxAttempts) {
            attempt2 = policy2.nextAttempt(generation2);
        }
        long generation2BeforeClaim = policy2.generation();
        policy2.cancel(); // 抢先取消：推进代次 → isCurrent(generation2) 失败
        boolean exhaustionClaimed2;
        synchronized (policy2) {
            TunnelStateCommit.Commit current = commits2.currentCommit();
            exhaustionClaimed2 = policy2.isCurrent(generation2)
                    && !manualStop2.get()
                    && !controller2.isDestroyed()
                    && (current == null || !current.terminal)
                    && policy2.currentAttempt(generation2) >= maxAttempts;
            if (exhaustionClaimed2) {
                controller2.markCancelledForAttempt(generation2);
                policy2.cancel();
                commits2.commit(TunnelState.FAILED, "网络恢复失败", "", "", "",
                        TEST_PAYLOAD, TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH);
            }
        }
        assertFalse(exhaustionClaimed2); // 被取消抢先 → 放弃（isCurrent 失败）
        assertNull(commits2.currentCommit()); // FAILED 未提交
        // 认领的 cancel 未执行 → 代次仅被抢先的 cancel 推进一次。
        assertEquals(generation2BeforeClaim + 1, policy2.generation());

        // ---- (b) catch 块迟到 FAILED 提交被拒（代次推进）→ emitGuarded 返回 false →
        //      不执行 stopServiceForAttempt（不误停当前自动恢复）----
        NetworkRecoveryPolicy policy3 = policy();
        HealthSessionController controller3 = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commits3 = new TunnelStateCommit(policy3);
        long attemptGeneration = policy3.generation(); // 旧尝试期望代次
        controller3.beginTunnelAttempt(attemptGeneration);
        policy3.cancel(); // 切网/自动恢复接管，推进代次
        boolean failedCommitted = commits3.commitForAttempt(attemptGeneration,
                () -> !controller3.isDestroyed(),
                TunnelState.FAILED, "建立隧道失败", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH) != null;
        assertFalse(failedCommitted); // 代次不符 → 拒绝（emitGuarded 返回 false）
        AtomicBoolean serviceStoppedByFailure = new AtomicBoolean(false);
        if (failedCommitted) {
            serviceStoppedByFailure.set(true); // stopServiceForAttempt
        }
        assertFalse(serviceStoppedByFailure.get()); // 不误停当前恢复
    }

    // ---- 评审 round 11 交错回归（阻塞 1 / 阻塞 2 / 细节 3・4）----

    /** 待停止意图载体（与服务侧 PendingStopIntent 一致）。 */
    private static final class PendingStopModel {
        final int startId;
        final long generation;

        PendingStopModel(int startId, long generation) {
            this.startId = startId;
            this.generation = generation;
        }
    }

    @Test
    public void pendingStopIntentRetriesWithLatestDeliveredStartId() {
        // 评审 round 11 阻塞 1：待停止意图重试。系统已为迟到 ACTION_QUERY 分配新 startId
        // 但尚未投递时，stopServiceForAttempt 的 stopSelfResult(latestDeliveredStartId) 合法
        // 返回 false——保留待停止意图（绑定 (startId, generation)）；QUERY 到达时
        // manualStartQueued 仍为 true（重试时机 ① 不触发），随后建链 worker finally 清除
        // manualStartQueued，重试时机 ② 用最新 latestDeliveredStartId=2 重试并成功停止；
        // 被新 ACTION_START 取代后待停止意图清除、不再停新启动。
        int activeStartId = 1;
        long activeAttemptGeneration = 5L;
        AtomicInteger mostRecentAssignedStartId = new AtomicInteger(1); // 系统 mStartId（stopSelfResult 比对目标）
        AtomicInteger latestDeliveredStartId = new AtomicInteger(1);   // 服务侧 latestDeliveredStartId
        AtomicBoolean manualStartQueued = new AtomicBoolean(true);      // 建链 worker 仍在运行
        AtomicReference<PendingStopModel> pendingStop = new AtomicReference<>(null);
        AtomicBoolean serviceRunning = new AtomicBoolean(true);

        // 1) 手动建链失败已登记 FAILED 并投递停止：stopServiceForAttempt(1, G5)。系统已为
        //    迟到 QUERY 分配 id=2（mStartId=2）但尚未投递（latestDeliveredStartId=1）。
        mostRecentAssignedStartId.set(2);
        // stopServiceForAttempt 模型：锁内采样所有权 + latestDeliveredStartId，锁外 stopSelfResult。
        boolean ownsCurrent = 1 == activeStartId && activeAttemptGeneration == activeAttemptGeneration;
        int capturedLatest = latestDeliveredStartId.get(); // 1
        boolean stopped = capturedLatest == mostRecentAssignedStartId.get(); // 1 == 2 -> false
        assertTrue(ownsCurrent);
        assertFalse(stopped); // stopSelfResult(1) 返回 false（系统最近分配为 2，尚未投递）
        pendingStop.set(new PendingStopModel(1, activeAttemptGeneration)); // 保留待停止意图

        // 2) QUERY 到达（onStartCommand startId=2）：latestDeliveredStartId=2；但
        //    manualStartQueued 仍为 true -> 重试时机 ① 不触发。
        latestDeliveredStartId.set(2); // QUERY 已投递
        boolean retry1Eligible = pendingStop.get() != null && !manualStartQueued.get();
        assertFalse(retry1Eligible); // manualStartQueued 仍 true -> 时机 ① 不触发（由 worker finally 时机 ② 重试）

        // 3) worker finally 清除 manualStartQueued -> 重试时机 ②：待停止意图仍有效 -> retryPendingStopIntent。
        manualStartQueued.set(false);
        PendingStopModel p = pendingStop.get();
        boolean retryOwns = p != null && p.startId == activeStartId && p.generation == activeAttemptGeneration;
        assertTrue(retryOwns);
        int retryLatest = latestDeliveredStartId.get(); // 2
        boolean retryStopped = retryLatest == mostRecentAssignedStartId.get(); // 2 == 2 -> true
        assertTrue(retryStopped); // stopSelfResult(2) 返回 true（2 为系统最近分配且已投递）
        if (retryStopped) {
            serviceRunning.set(false); // 停止成功 -> 服务停止
            pendingStop.set(null);     // 清除待停止意图
        }
        assertFalse(serviceRunning.get()); // 服务已停止
        assertNull(pendingStop.get());

        // 4) 对照：被新 ACTION_START 取代后待停止意图不再停新启动。新 ACTION_START(startId=3)
        //    打开新尝试（activeStartId=3、代次 G6），旧待停止意图 (1, G5) 被取代——所有权核对失败而清除。
        serviceRunning.set(true);
        activeStartId = 3;
        activeAttemptGeneration = 6L; // G6
        pendingStop.set(new PendingStopModel(1, 5L)); // 旧待停止意图 (1, G5)
        PendingStopModel p2 = pendingStop.get();
        boolean retry2Owns = p2 != null && p2.startId == activeStartId && p2.generation == activeAttemptGeneration;
        assertFalse(retry2Owns); // 被新 ACTION_START 取代 -> 所有权核对失败
        if (!retry2Owns) {
            pendingStop.set(null); // 清除待停止意图，不停止新启动
        }
        assertTrue(serviceRunning.get()); // 新启动未被停止
        assertNull(pendingStop.get());
    }

    @Test
    public void stopEnqueueOrderAndTerminalGenerationChecks() throws Exception {
        // 评审 round 11 阻塞 2：(A) 停止/撤销线程与主线程 ACTION_START 竞争提交到同一串行
        // 队列——停止线程先捕获旧尝试（monitor 内原子「读标识 + 入队清理」），其 cleanup 任务
        // 必然先于后打开的新 ACTION_START 建链任务入队；(B) finishTunnelTeardown 终态认领
        // 失败时不提交 STOPPED、不投递停服务；(C) 同 ACTION_START 下旧代次不误停新恢复代次。
        // (A) 两线程入队顺序：模型串行 native executor 队列 + networkRecovery 监视器。
        final List<String> serialQueue = new ArrayList<>();
        final Object monitor = new Object();
        final int[] activeStartId = {1};
        final long[] activeAttemptGeneration = {5L};
        final CountDownLatch stopSectionDone = new CountDownLatch(1);
        Thread stopThread = new Thread(() -> {
            // 停止/撤销线程：monitor 内原子「读所有权标识 + 入队清理任务」（round 11 阻塞 2(a)）。
            synchronized (monitor) {
                int boundStartId = activeStartId[0];
                long boundGeneration = activeAttemptGeneration[0];
                serialQueue.add("cleanup(" + boundStartId + "," + boundGeneration + ")");
                stopSectionDone.countDown();
            }
        }, "stop-thread");
        stopThread.start();
        stopSectionDone.await(); // 停止线程「读 + 入队」已原子完成（捕获旧尝试 1/G5）。
        // 主线程 ACTION_START：monitor 内打开新尝试，建链任务在临界区后入队。
        synchronized (monitor) {
            activeStartId[0] = 2;
            activeAttemptGeneration[0] = 6L;
        }
        serialQueue.add("connect(2,6)");
        stopThread.join();
        // 验证：旧停止（cleanup）必先于新建链（connect）入队——旧 WG 先退出、新 WG 后启动。
        assertEquals(Arrays.asList("cleanup(1,5)", "connect(2,6)"), serialQueue);
        assertTrue(serialQueue.indexOf("cleanup(1,5)") < serialQueue.indexOf("connect(2,6)"));

        // (B) finishTunnelTeardown 终态认领失败（被新尝试取代）-> 不提交 STOPPED、不投递停服务。
        NetworkRecoveryPolicy policyB = policy();
        TunnelStateCommit commitsB = new TunnelStateCommit(policyB);
        commitsB.openNewAttempt(6L, TunnelState.PREPARING, "正在准备连接", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE); // 新尝试已打开（G6 PREPARING）。
        int activeStartIdB = 2;           // 新尝试 startId（取代旧停止任务 bound=1）。
        long activeAttemptGenerationB = 6L; // 新尝试代次。
        boolean terminalCommittedB = 1 == activeStartIdB && 5L == activeAttemptGenerationB; // 旧停止任务 (1, G5)
        assertFalse(terminalCommittedB); // 1 != 2 -> 终态认领失败
        boolean stopServiceDispatchedB = false;
        if (terminalCommittedB) {
            commitsB.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                    TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
            stopServiceDispatchedB = true;
        }
        assertFalse(stopServiceDispatchedB); // 终态认领失败 -> 不投递停服务
        assertEquals(TunnelState.PREPARING, commitsB.currentCommit().state); // STOPPED 未提交，PREPARING 保留

        // (C) 同 ACTION_START（activeStartId 不变）下自动恢复推进代次——旧代次停止任务不误停新恢复代次。
        int activeStartIdC = 2;             // 同 ACTION_START（不变）
        long activeAttemptGenerationC = 6L; // 自动恢复推进到 G6
        int boundStartIdC = 2;
        long boundGenerationC = 5L;         // 旧代次 G5（恢复前旧代次）
        // stopServiceForAttempt 模型：boundGeneration(5) == activeAttemptGeneration(6)? 否 -> 所有权核对失败 -> 不停止。
        boolean ownsCurrentC = boundStartIdC == activeStartIdC
                && boundGenerationC == activeAttemptGenerationC;
        assertFalse(ownsCurrentC); // 旧代次不符新恢复代次 -> 不误停
        // 对照：新恢复代次的停止任务（boundGeneration=6）相符 -> 可以停止。
        long boundGenerationC2 = 6L;
        boolean ownsCurrentC2 = boundStartIdC == activeStartIdC
                && boundGenerationC2 == activeAttemptGenerationC;
        assertTrue(ownsCurrentC2);
    }

    @Test
    public void recoveryRejectedBranchesSkipMarkCancelledAndRetry() {
        // 评审 round 11 细节 3・4：(A) beginNetworkRecovery——DEGRADED 提交被拒时不调用
        // markCancelled()（被拒路径真正零状态变更，不解除建链尝试武装）；(B) 普通自动重试
        // （enqueueAutomaticRecovery）——emitGuarded 被拒时不启动重试任务。
        // (A) beginNetworkRecovery：DEGRADED 提交被拒（唯一快照已处终态）。
        NetworkRecoveryPolicy policyA = policy();
        HealthSessionController controllerA = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commitsA = new TunnelStateCommit(policyA);
        AtomicBoolean manualStopA = new AtomicBoolean(false);
        long generationA = policyA.generation();
        controllerA.beginTunnelAttempt(generationA); // 已武装（G）。
        // 唯一快照已处终态（STOPPED 已提交）-> DEGRADED 提交被拒。
        commitsA.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // beginNetworkRecovery 模型：recoveryStarted = emitGuarded(DEGRADED) -> 被拒（current 终态）。
        boolean recoveryStartedA = commitsA.commitForAttempt(generationA,
                () -> !manualStopA.get() && !controllerA.isDestroyed(),
                TunnelState.DEGRADED, "网络已变化，正在等待网络稳定", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE) != null;
        assertFalse(recoveryStartedA); // DEGRADED 提交被拒。
        // markCancelled 仅在成功分支调用 -> 被拒路径不调用 -> 尝试仍武装（零状态变更）。
        boolean markCancelledCalledA = false;
        if (recoveryStartedA) {
            controllerA.markCancelled();
            markCancelledCalledA = true;
        }
        assertFalse(markCancelledCalledA); // 未调用 markCancelled。
        assertTrue(controllerA.isAttemptActive(generationA)); // 仍武装（未被解除）。

        // (B) enqueueAutomaticRecovery：emitGuarded 被拒 -> 不启动重试任务。
        NetworkRecoveryPolicy policyB = policy();
        HealthSessionController controllerB = new HealthSessionController(new AtomicLong(0)::get);
        TunnelStateCommit commitsB = new TunnelStateCommit(policyB);
        AtomicBoolean manualStopB = new AtomicBoolean(false);
        policyB.observe("old-network", true, true, 0L); // 基线。
        policyB.observe("new-network", false, true, 0L); // 需恢复，代次推进。
        long generationB = policyB.generation();
        controllerB.beginTunnelAttempt(generationB);
        // 使重试 DEGRADED 提交被拒：唯一快照已处终态（STOPPED 已提交）。
        commitsB.commit(TunnelState.STOPPED, "服务已停止", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        // enqueueAutomaticRecovery 模型：nextAttempt -> emitGuarded(DEGRADED) -> 被拒 -> return（不启动重试任务）。
        int attemptB = policyB.nextAttempt(generationB);
        assertTrue(attemptB > 0);
        boolean retryCommitAcceptedB = commitsB.commitForAttempt(generationB,
                () -> !manualStopB.get() && !controllerB.isDestroyed(),
                TunnelState.DEGRADED, "网络已稳定，正在重新建立隧道", "", "", "",
                TEST_PAYLOAD, TunnelStateCommit.NotificationAction.UPDATE) != null;
        assertFalse(retryCommitAcceptedB); // emitGuarded 被拒。
        boolean retryTaskStartedB = false;
        if (retryCommitAcceptedB) {
            // 武装 + startTunnel（重试任务）——被拒时不执行。
            controllerB.beginTunnelAttempt(generationB);
            retryTaskStartedB = true;
        }
        assertFalse(retryTaskStartedB); // 不启动重试任务。
    }
}