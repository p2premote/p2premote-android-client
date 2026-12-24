package top.p2premote.android;

import org.junit.Test;

import java.net.Socket;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * HealthSessionController JVM 单测（评审 round 3 阻塞 1 / round 4 阻塞 1、2、3 /
 * round 5 阻塞 1、2）：覆盖会话隔离交错——「旧 Pong / 旧 watchdog 在新会话发布后
 * 恢复」「旧会话不误认领测速 / 不触发停机」「旧任务释放门不影响新会话门」「过期
 * offer 立即拒绝」「实时代次已推进但旧会话未摘除时执行点拒绝停机」「取消/销毁后
 * 迟到的 install 被拒绝且不占槽」——以及 install/beginStop 原子性、测速会话绑定
 * 认领、注入时钟确定性。round 5 新增：claimTimeoutStop 单临界区「核对+摘除」原子
 * 认领（含超时条件重读与全部拒绝分支）、isAttemptActive 武装状态查询、「同步取消
 * 落在最后核对之后」的服务顺序回归。测速请求以任意 Object 承载（控制器零依赖设计）。
 */
public final class HealthSessionControllerTest {

    /** 注入时钟：单测中确定性控制 elapsedRealtime 语义。 */
    private static final class FakeClock {
        final AtomicLong now = new AtomicLong(0);

        long get() {
            return now.get();
        }
    }

    private static HealthSessionController.Session session(long generation) {
        return new HealthSessionController.Session(generation, 7L, "100.99.71.38", 41119);
    }

    /** 武装 + 安装的正常路径（round 4 阻塞 3：install 要求已武装且代次一致）。 */
    private static HealthSessionController.Session armedInstall(HealthSessionController c, long generation) {
        HealthSessionController.Session s = session(generation);
        c.beginTunnelAttempt(generation);
        assertTrue(c.install(s));
        return s;
    }

    // ---- install / 建链尝试守卫（round 4 阻塞 3）----

    @Test
    public void installRequiresArmedAttemptAndMatchingGeneration() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        // 未武装：拒绝（不占槽、不启动线程）。
        assertFalse(c.install(session(7)));
        assertFalse(c.isRunning());
        // 武装但代次不符：拒绝。
        c.beginTunnelAttempt(7);
        assertFalse(c.install(session(8)));
        // 武装但会话为 null：拒绝（防御守卫）。
        assertFalse(c.install(null));
        assertFalse(c.isRunning());
        // 武装且代次一致：成功；已运行中再安装：拒绝（不装第二个会话）。
        assertTrue(c.install(session(7)));
        assertFalse(c.install(session(7)));
        assertTrue(c.isRunning());
    }

    @Test
    public void installRejectedWhenCancelledAfterPrecheckBeforeInstall() {
        // 评审 round 4 阻塞 3：最后一次预检代次通过后、调用 install 之前发生取消——
        // install 锁内被拒绝且不占用后续新会话槽位。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        c.beginTunnelAttempt(7); // 预检通过（代次一致、已武装）
        c.markCancelled(); // 随后取消/代次推进发生（beginNetworkRecovery / stopTunnel）
        assertFalse(c.install(session(7))); // install 被拒绝
        assertFalse(c.isRunning()); // 不占用槽位
        // 后续新尝试（恢复重试 / 手动重启）仍可正常安装。
        HealthSessionController.Session next = armedInstall(c, 8);
        assertTrue(c.isCurrent(next));
    }

    @Test
    public void installRejectedWhenDestroyedAfterPrecheck() {
        // 评审 round 4 阻塞 3：预检通过后发生销毁——install 永久拒绝，重新武装无效。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        c.beginTunnelAttempt(7);
        c.markDestroyed();
        assertFalse(c.install(session(7)));
        assertFalse(c.isRunning());
        c.beginTunnelAttempt(8); // 销毁后重新武装：仍永久拒绝（服务实例已销毁）
        assertFalse(c.install(session(8)));
        assertFalse(c.isRunning());
    }

    @Test
    public void installRejectedForForeignGenerationAfterRearm() {
        // 评审 round 4 阻塞 3：新尝试重新武装后，旧代次会话迟到安装——代次不符拒绝。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session oldSession = armedInstall(c, 7);
        c.markCancelled();
        c.beginTunnelAttempt(8);
        c.beginStop(); // 停止旧会话（释放槽位）
        assertFalse(c.install(oldSession)); // 旧代次会话：代次不符，拒绝
        assertFalse(c.isRunning());
        HealthSessionController.Session next = armedInstall(c, 8);
        assertTrue(c.isCurrent(next));
    }

    @Test
    public void installAcceptsFirstSessionAndRejectsSecondWhileRunning() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session first = armedInstall(c, 1);
        // 旧会话未停止：绝不安装第二个会话/线程（startHealthClient 据此跳过）。
        assertFalse(c.install(session(2)));
        assertTrue(c.isRunning());
        assertSame(first, c.currentSession());
    }

    @Test
    public void installResetsSharedStateForFreshSession() {
        FakeClock clock = new FakeClock();
        HealthSessionController c = new HealthSessionController(clock::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        c.recordFailReason(a, "boom");
        assertTrue(c.recordPong(a, 42));
        assertTrue(c.offerSpeedTest(new Object(), a));
        assertNotNull(c.tryBeginSpeedTest(a));
        // 停止后重装：失败原因/RTT/测速待认领/测速门全部复位，成功时间基线取安装时刻。
        c.beginStop();
        clock.now.set(500);
        HealthSessionController.Session b = armedInstall(c, 2);
        assertEquals(-1, c.latencyMs());
        assertEquals("", c.failReason());
        assertFalse(c.isHandshakeReady());
        assertFalse(c.isSpeedTestRunning());
        assertNull(c.claimSpeedTest(b));
        assertEquals(0, c.elapsedSinceLastSuccessMs());
    }

    // ---- 尝试活动状态与同步取消顺序回归（round 5 阻塞 2）----

    @Test
    public void attemptActiveFollowsArmCancelDestroy() {
        // isAttemptActive：CONNECTED 发布资格核验读取——武装且代次一致才 true。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        assertFalse(c.isAttemptActive(7)); // 未武装：false
        c.beginTunnelAttempt(7);
        assertTrue(c.isAttemptActive(7));  // 武装且代次一致：true
        assertFalse(c.isAttemptActive(8)); // 代次不符：false
        c.markCancelled();
        assertFalse(c.isAttemptActive(7)); // 取消解除武装：false
        c.beginTunnelAttempt(8);
        assertTrue(c.isAttemptActive(8));
        c.markDestroyed();
        assertFalse(c.isAttemptActive(8)); // 销毁：永久 false
        c.beginTunnelAttempt(9);
        assertFalse(c.isAttemptActive(9)); // 销毁后重新武装：仍 false
    }

    @Test
    public void synchronousCancelBlocksConnectAndInstallForOldAttempt() {
        // 评审 round 5 阻塞 2 服务顺序回归（控制器层）：建链通过最后核对 →
        // ACTION_STOP/onRevoke 同步取消（markCancelled；排队的 stopTunnel 尚未
        // 执行）→ 旧建链恢复：CONNECTED 发布资格核验拒绝、install 拒绝且不占槽；
        // 新尝试（恢复重试/手动重启）仍可正常武装与安装。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        c.beginTunnelAttempt(7);                 // 建链武装（期望代次 7）
        assertTrue(c.isAttemptActive(7));        // 最后核对点：尝试活动 → 允许发布 CONNECTED
        c.markCancelled();                       // ACTION_STOP/onRevoke 同步取消落地
        assertFalse(c.isAttemptActive(7));       // 旧建链恢复：资格核验拒绝 → 不发布 CONNECTED
        assertFalse(c.install(session(7)));      // install 拒绝
        assertFalse(c.isRunning());              // 不占槽、不启动健康线程
        c.beginTunnelAttempt(8);                 // 新尝试
        assertTrue(c.install(session(8)));       // 新代次会话正常安装
        assertTrue(c.isRunning());
    }

    // ---- 会话身份守卫（round 3 阻塞 1）----

    @Test
    public void currentSessionIsNullWhenNotRunning() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        assertNull(c.currentSession());
        assertFalse(c.isRunning());
        HealthSessionController.Session a = armedInstall(c, 1);
        assertSame(a, c.currentSession());
        c.beginStop();
        assertNull(c.currentSession());
    }

    @Test
    public void staleThreadAfterNewSessionPublishedIsNotCurrent() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        assertTrue(c.isCurrent(a));
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 2);
        // 旧线程恢复：会话已被替换——isCurrent 恒 false，循环条件立即终止。
        assertFalse(c.isCurrent(a));
        assertTrue(c.isCurrent(b));
    }

    @Test
    public void oldPongAfterNewSessionPublishedIsRejected() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 2);
        // 旧会话 a 的 Pong 在新会话发布后到达：身份校验拒绝，绝不污染新会话 RTT/成功时间。
        assertFalse(c.recordPong(a, 5));
        assertEquals(-1, c.latencyMs());
        // 新会话 Pong：-1 → 7 视为变化，需要刷新 UI。
        assertTrue(c.recordPong(b, 7));
        assertEquals(7, c.latencyMs());
        // 旧会话引用再次到达：仍被拒绝；新会话 RTT 不受影响。
        assertFalse(c.recordPong(a, 5));
        assertEquals(7, c.latencyMs());
        // 同值重复 Pong：无变化，不需要刷新 UI。
        assertFalse(c.recordPong(b, 7));
        assertEquals(7, c.latencyMs());
        assertTrue(c.recordPong(b, 9));
        assertEquals(9, c.latencyMs());
    }

    @Test
    public void oldHandshakeOperationsAfterNewSessionPublishedAreRejected() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        // HelloAck 成功：RTT 重置/握手就绪/失败原因清空在同一临界区原子完成。
        assertTrue(c.markHandshakeReady(a));
        assertTrue(c.isHandshakeReady());
        c.recordFailReason(a, "stale-reason");
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 2);
        assertFalse(c.isHandshakeReady()); // install 复位握手标记
        // 旧线程恢复后标记握手/清标记/写失败原因：全部被拒绝，新会话状态不受影响。
        assertFalse(c.markHandshakeReady(a));
        assertFalse(c.isHandshakeReady());
        assertTrue(c.markHandshakeReady(b));
        c.markHandshakeDown(a); // 旧线程清新会话握手标记：必须被拒绝
        assertTrue(c.isHandshakeReady());
        c.recordFailReason(a, "stale"); // 旧会话覆盖失败原因：必须被拒绝
        assertEquals("", c.failReason());
        c.recordFailReason(b, "current");
        assertEquals("current", c.failReason());
        c.markHandshakeDown(b); // 当前会话清标记：生效
        assertFalse(c.isHandshakeReady());
    }

    @Test
    public void socketPublishAndClearRespectSessionOwnership() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        Socket sockA = new Socket();
        c.publishSocket(a, sockA);
        assertSame(sockA, c.currentSocket());
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 2);
        assertNull(c.currentSocket()); // install 清空 socket
        Socket sockB = new Socket();
        c.publishSocket(b, sockB);
        // 旧线程发布 socket：身份守卫拒绝，新会话连接不受影响。
        c.publishSocket(a, sockA);
        assertSame(sockB, c.currentSocket());
        c.clearSocketIfOwn(sockA); // 非当前连接：不清
        assertSame(sockB, c.currentSocket());
        c.clearSocketIfOwn(null); // null 入参：不清、不崩溃
        assertSame(sockB, c.currentSocket());
        c.clearSocketIfOwn(sockB); // 当前连接：清除
        assertNull(c.currentSocket());
    }

    // ---- 超时停机门（round 3 阻塞 1 / round 4 阻塞 2）----

    @Test
    public void oldWatchdogCannotTriggerStopAfterNewSessionPublished() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 7);
        // 执行点复核：期望会话仍当前且代次与实时一致 → 允许停机。
        assertTrue(c.canExecuteTimeoutStop(a, 7));
        // 运行中但期望会话为 null：拒绝。
        assertFalse(c.canExecuteTimeoutStop(null, 7));
        // 新会话已发布：旧 watchdog 的期望会话已作废 → 跳过停机。
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 8);
        assertFalse(c.canExecuteTimeoutStop(a, 7));
        // 代次已变化：期望会话即使仍当前，代次不符也跳过。
        assertFalse(c.canExecuteTimeoutStop(b, 7));
        assertTrue(c.canExecuteTimeoutStop(b, 8));
        // 停止后：无当前会话，任何停机任务都不得执行。
        c.beginStop();
        assertFalse(c.canExecuteTimeoutStop(b, 8));
        // 期望会话为 null：恒 false。
        assertFalse(c.canExecuteTimeoutStop(null, 8));
    }

    @Test
    public void timeoutStopRejectedWhenLiveGenerationAdvancedButSessionStillInstalled() {
        // 评审 round 4 阻塞 2：任务入队后实时网络代次已递增（policy observe 的
        // generation++ 已发生），旧会话尚未摘除（beginNetworkRecovery 还没走到
        // stopHealthClient）——执行点按「实时代次」复核：必须拒绝，不得触发
        // 手动停止与取消新网络恢复。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 7);
        // 实时代次已推进到 8，但会话 a 仍安装且当前（摘除尚未发生）。
        assertTrue(c.isCurrent(a));
        assertFalse(c.canExecuteTimeoutStop(a, 8)); // 实时代次不符 → 执行点拒绝
        // 对照：实时代次仍为 7（尚未推进）→ 允许。
        assertTrue(c.canExecuteTimeoutStop(a, 7));
    }

    @Test
    public void claimTimeoutStopRequiresAllEligibilityAndDetachesAtomically() {
        // 评审 round 5 阻塞 1：claimTimeoutStop 在单一临界区内完成「资格核对 +
        // 原子作废摘除捕获」——任一条件不满足返回 null 且不改变状态；全部满足
        // 才捕获并作废（含待认领测速请求与测速门，与 beginStop 摘除语义一致）。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        // 已停止（未运行）：拒绝。
        HealthSessionController.Session a0 = armedInstall(c, 1);
        c.beginStop();
        assertNull(c.claimTimeoutStop(a0, 1, 0));
        // 运行中会话 a（代次 2，时钟 0：elapsed=0）：
        HealthSessionController.Session a = armedInstall(c, 2);
        Object pending = new Object();
        assertTrue(c.offerSpeedTest(pending, a));
        assertNotNull(c.tryBeginSpeedTest(a));
        assertNull(c.claimTimeoutStop(null, 2, 0));          // 期望会话为 null：拒绝
        assertNull(c.claimTimeoutStop(session(2), 2, 0));    // 同代次不同对象：身份不符拒绝
        assertNull(c.claimTimeoutStop(a, 3, 0));             // 实时代次已推进：拒绝
        assertNull(c.claimTimeoutStop(a, 2, 1000));          // 超时条件不成立（elapsed 0 < 1000）：拒绝
        assertTrue(c.isRunning());                           // 以上拒绝均不改变状态
        // 全部满足：原子认领 + 摘除捕获。
        HealthSessionController.StopTargets targets = c.claimTimeoutStop(a, 2, 0);
        assertNotNull(targets);
        assertSame(a, targets.session);
        assertSame(pending, targets.speedTestRequest);       // 待认领测速请求一并捕获
        assertFalse(c.isRunning());                          // 会话已作废摘除
        assertFalse(c.isSpeedTestRunning());                 // 测速门已释放（与 beginStop 同语义）
        assertNull(c.claimSpeedTest(a));
        // 二次认领：未运行 → 拒绝。
        assertNull(c.claimTimeoutStop(a, 2, 0));
    }

    // ---- 测速：会话绑定认领与操作身份（round 3 阻塞 1 / round 4 阻塞 1）----

    @Test
    public void speedTestClaimIsSessionBound() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        Object reqForA = new Object();
        assertTrue(c.offerSpeedTest(reqForA, a));
        // 待认领绑定会话 a：同代次的另一 Session 对象（身份不符）不能认领。
        assertNull(c.claimSpeedTest(session(1)));
        assertSame(reqForA, c.claimSpeedTest(a)); // 绑定会话认领成功
        assertNull(c.claimSpeedTest(a)); // 认领后待认领为空
        // 会话被替换：旧会话（不再当前）不能认领。
        c.beginStop();
        assertNull(c.claimSpeedTest(a));
        // 新会话安装后：绑定旧会话的请求（若仍在）新会话不能认领；自己的请求可认领。
        HealthSessionController.Session b = armedInstall(c, 2);
        assertNull(c.claimSpeedTest(b));
        Object reqForB = new Object();
        assertTrue(c.offerSpeedTest(reqForB, b));
        assertSame(reqForB, c.claimSpeedTest(b));
    }

    @Test
    public void offerSpeedTestRejectedAfterSessionReplaced() {
        // 评审 round 4 阻塞 1c：会话被替换后，旧 control 任务迟到的 offer 在锁内
        // 被拒绝——请求不入队、不占用 control executor 一整个测速超时。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        assertTrue(c.offerSpeedTest(new Object(), a)); // 当前会话：预约与入队成功
        c.beginStop();
        armedInstall(c, 2);
        assertFalse(c.offerSpeedTest(new Object(), a)); // 绑定会话已过期：拒绝
        assertFalse(c.offerSpeedTest(new Object(), null)); // 无绑定会话：拒绝
        assertNull(c.claimSpeedTest(c.currentSession())); // 被拒绝的请求未入队
    }

    @Test
    public void oldTaskEndSpeedTestCannotReleaseNewSessionGate() {
        // 评审 round 4 阻塞 1a：旧任务的 endSpeedTest(旧令牌) 不能提前释放新会话
        // 进行中的测速门。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        HealthSessionController.SpeedTestHandle handleA = c.tryBeginSpeedTest(a);
        assertNotNull(handleA);
        assertNull(c.tryBeginSpeedTest(a)); // 门被占用：第二次进入被拒绝
        // 会话被替换：beginStop 原子作废旧身份并释放门；新会话安装并占用门。
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 2);
        HealthSessionController.SpeedTestHandle handleB = c.tryBeginSpeedTest(b);
        assertNotNull(handleB);
        // 旧任务 finally 用旧令牌释放：身份不符——忽略，新会话门仍被占用。
        c.endSpeedTest(handleA);
        assertTrue(c.isSpeedTestRunning());
        c.endSpeedTest(null); // null 令牌：忽略
        assertTrue(c.isSpeedTestRunning());
        // 当前持有者释放：门释放。
        c.endSpeedTest(handleB);
        assertFalse(c.isSpeedTestRunning());
    }

    @Test
    public void staleThreadCannotOccupyNewSessionSpeedTestGate() {
        // 评审 round 4 阻塞 1b：旧线程恢复后调用 tryBeginSpeedTest(旧会话)——
        // 会话过期返回 null，不能占用新会话的测速门。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        c.beginStop();
        HealthSessionController.Session b = armedInstall(c, 2);
        assertNull(c.tryBeginSpeedTest(a)); // 旧会话过期：占门失败
        assertNotNull(c.tryBeginSpeedTest(b)); // 新会话：可正常占用
    }

    @Test
    public void beginStopAtomicallyCapturesPendingSpeedTestAndInvalidatesGate() {
        // 评审 round 4 阻塞 1c：beginStop 在同一锁内捕获待认领请求、作废测速身份并释放门。
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        Object pending = new Object();
        assertTrue(c.offerSpeedTest(pending, a));
        HealthSessionController.SpeedTestHandle handle = c.tryBeginSpeedTest(a);
        assertNotNull(handle);
        HealthSessionController.StopTargets targets = c.beginStop();
        assertSame(pending, targets.speedTestRequest); // 原子捕获
        assertNull(c.claimSpeedTest(a)); // 待认领已清空
        assertFalse(c.isSpeedTestRunning()); // 门已释放
        c.endSpeedTest(handle); // 旧令牌：门已不存在，无效果
        // 新会话安装后：门空闲、可重新占用。
        HealthSessionController.Session b = armedInstall(c, 2);
        assertNotNull(c.tryBeginSpeedTest(b));
    }

    @Test
    public void clearSpeedTestIfSameOnlyClearsMatchingRequest() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        Object req = new Object();
        Object other = new Object();
        assertTrue(c.offerSpeedTest(req, a));
        c.clearSpeedTestIfSame(other); // 身份不符：不清
        assertSame(req, c.claimSpeedTest(a));
        assertTrue(c.offerSpeedTest(req, a));
        c.clearSpeedTestIfSame(req); // 身份相符：清除
        assertNull(c.claimSpeedTest(a));
    }

    @Test
    public void speedTestRunningGateIsMutualExclusion() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        HealthSessionController.SpeedTestHandle handle = c.tryBeginSpeedTest(a);
        assertNotNull(handle);
        assertTrue(c.isSpeedTestRunning());
        assertNull(c.tryBeginSpeedTest(a)); // 已在运行：拒绝第二个进入
        c.endSpeedTest(handle);
        assertFalse(c.isSpeedTestRunning());
        assertNotNull(c.tryBeginSpeedTest(a));
    }

    @Test
    public void waitForNextHeartbeatWakesImmediatelyWhenSpeedTestOffered() throws Exception {
        HealthSessionController c = new HealthSessionController(System::currentTimeMillis);
        HealthSessionController.Session a = armedInstall(c, 1);
        long startedAt = System.nanoTime();
        Thread waiter = new Thread(() -> c.waitForNextHeartbeatOrSpeedTest(a, 5_000L));
        waiter.start();
        Thread.sleep(50L);
        Object req = new Object();
        assertTrue(c.offerSpeedTest(req, a));
        waiter.join(1_000L);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
        assertFalse("等待线程应在测速入队后立即唤醒", waiter.isAlive());
        assertTrue("唤醒耗时应远小于心跳间隔，实际=" + elapsedMs + "ms", elapsedMs < 1_000L);
        assertSame(req, c.claimSpeedTest(a));
    }

    @Test
    public void waitForNextHeartbeatWakesImmediatelyWhenSessionStopped() throws Exception {
        HealthSessionController c = new HealthSessionController(System::currentTimeMillis);
        HealthSessionController.Session a = armedInstall(c, 1);
        long startedAt = System.nanoTime();
        Thread waiter = new Thread(() -> c.waitForNextHeartbeatOrSpeedTest(a, 5_000L));
        waiter.start();
        Thread.sleep(50L);
        c.beginStop();
        waiter.join(1_000L);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
        assertFalse("等待线程应在会话停止后立即唤醒", waiter.isAlive());
        assertTrue("停止唤醒耗时应远小于心跳间隔，实际=" + elapsedMs + "ms", elapsedMs < 1_000L);
    }

    // ---- beginStop 原子捕获 / 复位 / 时钟 ----

    @Test
    public void beginStopCapturesSessionThreadSocketAtomically() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = session(1);
        Thread thread = new Thread(() -> { }, "health-client-test");
        a.thread = thread;
        c.beginTunnelAttempt(1);
        assertTrue(c.install(a));
        Socket sock = new Socket();
        c.publishSocket(a, sock);
        assertTrue(c.markHandshakeReady(a));
        HealthSessionController.StopTargets targets = c.beginStop();
        // 原子捕获：会话、绑定线程、socket、握手标记一并取走/作废。
        assertSame(a, targets.session);
        assertSame(thread, targets.thread);
        assertSame(sock, targets.socket);
        assertNull(targets.speedTestRequest); // 无待认领测速请求
        assertFalse(c.isCurrent(a));
        assertFalse(c.isRunning());
        assertFalse(c.isHandshakeReady());
        assertNull(c.currentSocket());
        // 第二次停止：无可捕获对象（全 null），重复停止安全。
        HealthSessionController.StopTargets empty = c.beginStop();
        assertNull(empty.session);
        assertNull(empty.thread);
        assertNull(empty.socket);
        assertNull(empty.speedTestRequest);
    }

    @Test
    public void beginStopWithoutSessionReturnsEmptyTargets() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.StopTargets targets = c.beginStop();
        assertNull(targets.session);
        assertNull(targets.thread);
        assertNull(targets.socket);
        assertNull(targets.speedTestRequest);
    }

    @Test
    public void resetLatencyClearsToMinusOne() {
        HealthSessionController c = new HealthSessionController(new FakeClock()::get);
        HealthSessionController.Session a = armedInstall(c, 1);
        assertTrue(c.recordPong(a, 42));
        assertEquals(42, c.latencyMs());
        c.resetLatency();
        assertEquals(-1, c.latencyMs());
    }

    @Test
    public void elapsedSinceLastSuccessUsesInjectedClock() {
        FakeClock clock = new FakeClock();
        HealthSessionController c = new HealthSessionController(clock::get);
        clock.now.set(100);
        HealthSessionController.Session a = armedInstall(c, 1); // 成功时间基线 = 100
        clock.now.set(250);
        assertTrue(c.recordPong(a, 5)); // 成功时间基线更新为 250
        clock.now.set(400);
        assertEquals(150, c.elapsedSinceLastSuccessMs());
        assertEquals(5, c.latencyMs());
    }
}