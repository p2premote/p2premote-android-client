package top.p2premote.android;

import java.net.Socket;
import java.util.function.LongSupplier;

/**
 * 健康会话状态机（评审 round 3 阻塞 1 / round 4 阻塞 1、3）：纯逻辑、无 Android
 * 依赖，JVM 单测直接覆盖会话隔离交错。健康会话共享状态（会话快照、绑定线程、
 * socket、握手标记、RTT、失败原因、测速待认领请求、测速门）的全部读写收敛到
 * 单一内部锁，且所有状态写入带会话身份校验：
 *
 * - 会话身份守卫：旧代次线程（暂停恢复后的 RTT 重置、旧 Pong 更新、旧 watchdog
 *   超时停机）醒来后发现会话已被替换，状态写入全部被拒绝，绝不污染新会话状态；
 * - 测速操作身份令牌（round 4 阻塞 1）：tryBeginSpeedTest(session) 在同一锁内
 *   校验「本会话仍当前且门空闲」并签发 SpeedTestHandle；endSpeedTest(handle)
 *   仅在令牌恰为当前持门者时释放门——旧任务结束不能提前释放新会话进行中的
 *   测速门，旧线程也不能占用新会话的测速门；
 * - 测速预约入队原子性（round 4 阻塞 1）：offerSpeedTest(request, boundSession)
 *   在同一锁内校验「绑定会话仍当前」，通过才入队（预约与入队原子）；会话已
 *   过期立即拒绝——请求不入队、不占用 control executor 一整个测速超时；
 *   beginStop 在锁内一并原子捕获并清空待认领请求、作废测速操作身份并释放门；
 * - 建链尝试守卫（round 4 阻塞 3）：beginTunnelAttempt(generation) 为本次建链
 *   尝试武装期望代次；install(session) 对未武装、代次不符、已取消或已销毁的
 *   会话在锁内直接拒绝——旧代次会话在取消/销毁后绝不可能安装成功，绝不启动
 *   健康线程、绝不占用槽位；
 * - 超时停机门（round 3 阻塞 1 / round 4 阻塞 2 / round 5 阻塞 1）：
 *   canExecuteTimeoutStop(expected, liveGeneration) 是纯查询复核；
 *   claimTimeoutStop(expected, liveGeneration, timeoutThresholdMs) 是**单一
 *   临界区**内的「资格复核（会话仍当前 + 代次一致 + 超时条件仍成立）+ 原子
 *   作废摘除捕获 StopTargets」——调用方在与 NetworkRecoveryPolicy 代次推进
 *   互斥的锁临界区内调用它（锁内零 I/O），核对与摘除之间不存在 Pong 刷新
 *   成功时间的 TOCTOU 窗口；StopTargets 的关闭/唤醒与 native 清理在锁外执行。
 * - 尝试活动状态查询（round 5 阻塞 2）：isAttemptActive(generation) 供调用方
 *   在发布 CONNECTED 前做显式资格核验——ACTION_STOP/onRevoke 同步取消入口
 *   立即 markCancelled 解除武装后恒 false；install 的锁内检查仍是原子兜底。
 *
 * 时钟注入（LongSupplier；生产注入 SystemClock::elapsedRealtime）使「成功时间 /
 * 超时判定」在单测中确定性可控。install 要求会话非 null 且与武装代次一致（服务
 * 侧保证）；测速请求以 Object 承载（生产为 SpeedTestRequest），保持本类零依赖。
 */
final class HealthSessionController {

    /**
     * 不可变健康会话快照（评审 round 2 建议 5）：startHealthClient 启动线程时
     * 一次性捕获，之后不可变。thread 由服务侧在 install 之前绑定（该赋值发生在
     * 单线程上下文，install 的锁提供可见性与原子性）；停止路径只中断绑定到该
     * 会话的线程，绝不误中断后继新线程。
     */
    static final class Session {
        final long generation;
        final long sourceDeviceId;
        final String peerVirtualIp;
        final int healthPort;
        Thread thread;

        Session(long generation, long sourceDeviceId, String peerVirtualIp, int healthPort) {
            this.generation = generation;
            this.sourceDeviceId = sourceDeviceId;
            this.peerVirtualIp = peerVirtualIp;
            this.healthPort = healthPort;
        }
    }

    /**
     * 测速操作身份令牌（评审 round 4 阻塞 1）：由 tryBeginSpeedTest 签发，携带
     * 所属会话与单调递增 run 号；endSpeedTest(handle) 仅在令牌恰为当前持门者
     * 时释放门——身份不符（null 令牌 / 旧任务令牌 / 他人令牌）一律忽略。
     */
    static final class SpeedTestHandle {
        final Session session;
        final long runId;

        SpeedTestHandle(Session session, long runId) {
            this.session = session;
            this.runId = runId;
        }
    }

    /** 停止路径的原子捕获结果（评审 round 3 阻塞 1 / round 4 阻塞 1）：无会话在运行时字段为 null。 */
    static final class StopTargets {
        final Session session;
        final Thread thread;
        final Socket socket;
        /** 锁内一并捕获的待认领测速请求（round 4 阻塞 1）：调用方锁外只唤醒/取消它。 */
        final Object speedTestRequest;

        StopTargets(Session session, Thread thread, Socket socket, Object speedTestRequest) {
            this.session = session;
            this.thread = thread;
            this.socket = socket;
            this.speedTestRequest = speedTestRequest;
        }
    }

    private final Object lock = new Object();
    private final LongSupplier elapsedClock;

    private boolean running = false;
    private Session session = null;
    private Socket socket = null;
    private boolean handshakeReady = false;
    private String failReason = "";
    /** 主动端用单调时钟最近一次测得的隧道 RTT；-1 表示尚无有效样本。 */
    private long latencyMs = -1;
    private long lastSuccessElapsedMs = 0;
    private Object pendingSpeedTest = null;
    private Session pendingSpeedTestSession = null;
    private boolean speedTestRunning = false;
    /** 当前测速门持有者身份令牌（评审 round 4 阻塞 1）；null 表示门空闲。 */
    private SpeedTestHandle activeSpeedTestHandle = null;
    private long speedTestRunId = 0;

    // ---- 建链尝试守卫（评审 round 4 阻塞 3）----
    /** 是否已有建链尝试武装（beginTunnelAttempt 置位；markCancelled/markDestroyed 解除）。 */
    private boolean attemptArmed = false;
    /** 武装尝试的期望代次；install 只接受与该代次一致的会话。 */
    private long attemptGeneration = Long.MIN_VALUE;
    /** 服务实例已销毁（onDestroy）：永久拒绝 install。 */
    private boolean destroyed = false;

    HealthSessionController(LongSupplier elapsedClock) {
        this.elapsedClock = elapsedClock;
    }

    /**
     * 武装一次建链尝试（评审 round 4 阻塞 3）：连接流程入口（startTunnel）调用，
     * 记录本次尝试的期望代次。install 在锁内只接受已武装且代次一致的会话；取消
     * （markCancelled）或销毁（markDestroyed）后，旧建链线程的迟到的 install
     * 一律被拒绝，绝不启动健康线程、绝不占用槽位。
     */
    void beginTunnelAttempt(long generation) {
        synchronized (lock) {
            attemptArmed = true;
            attemptGeneration = generation;
        }
    }

    /**
     * 取消/解除武装（评审 round 4 阻塞 3）：beginNetworkRecovery、stopTunnel 等
     * 取消点调用——此后 install 被拒绝，直到下一次 beginTunnelAttempt（恢复重试
     * / 手动重启重新武装）。
     */
    void markCancelled() {
        synchronized (lock) {
            attemptArmed = false;
        }
    }

    /**
     * 代次守卫的解除武装（评审 round 10 阻塞 1）：仅当当前武装正是传入代次的尝试
     * （attemptArmed && attemptGeneration == generation）时才解除——旧停止/清理任务
     * 在新 ACTION_START 已用新代次重新武装之后运行时，绝不清除新尝试的武装；新尝试
     * 的 install 资格不受旧停止任务影响。传入代次不是当前武装代次时零状态变更。
     */
    void markCancelledForAttempt(long generation) {
        synchronized (lock) {
            if (attemptArmed && attemptGeneration == generation) {
                attemptArmed = false;
            }
        }
    }

    /**
     * 销毁（评审 round 4 阻塞 3）：onDestroy 调用——永久拒绝 install（服务实例
     * 正在销毁，不应再安装任何健康会话）。
     */
    void markDestroyed() {
        synchronized (lock) {
            destroyed = true;
            attemptArmed = false;
        }
    }

    /**
     * 尝试是否仍处于活动武装状态（评审 round 5 阻塞 2）：已武装、未销毁且武装
     * 代次与传入代次一致。调用方（CONNECTED 发布点）据此做显式资格核验——
     * ACTION_STOP/onRevoke 同步取消入口立即 markCancelled 解除武装后恒 false，
     * 撤销/手动停止后的旧建链不会发布 CONNECTED；install 的锁内武装/取消/销毁/
     * 代次检查仍是会话安装的原子兜底。
     */
    boolean isAttemptActive(long generation) {
        synchronized (lock) {
            return attemptArmed && !destroyed && attemptGeneration == generation;
        }
    }

    /**
     * 服务实例是否已销毁（评审 round 9 阻塞 2/3a）：onDestroy 经 markDestroyed 置位
     * 后恒 true。流量轮询门控与恢复/失败提交守卫据此核验「非销毁」——销毁后不再
     * 启动轮询、不再登记恢复/失败状态。纯查询、零 I/O。
     */
    boolean isDestroyed() {
        synchronized (lock) {
            return destroyed;
        }
    }

    /**
     * 安装新会话（评审 round 3 阻塞 1 / round 4 阻塞 3）：锁内原子安装 running/
     * 会话/socket/握手标记/失败原因/RTT/成功时间基线/测速待认领/测速门并全部复位。
     * 拒绝条件：尝试未武装、代次不符、已销毁、已在运行（旧会话未停止）——一律
     * 返回 false，绝不安装第二个会话/线程、绝不占用槽位。
     */
    boolean install(Session candidate) {
        synchronized (lock) {
            if (!attemptArmed || destroyed || running) {
                return false;
            }
            if (candidate == null || candidate.generation != attemptGeneration) {
                return false;
            }
            running = true;
            session = candidate;
            socket = null;
            handshakeReady = false;
            failReason = "";
            latencyMs = -1;
            lastSuccessElapsedMs = elapsedClock.getAsLong();
            pendingSpeedTest = null;
            pendingSpeedTestSession = null;
            speedTestRunning = false;
            activeSpeedTestHandle = null;
            return true;
        }
    }

    boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    /** 当前会话快照（未运行时为 null）：测速门禁与请求绑定读取它。 */
    Session currentSession() {
        synchronized (lock) {
            return running ? session : null;
        }
    }

    Socket currentSocket() {
        synchronized (lock) {
            return socket;
        }
    }

    boolean isHandshakeReady() {
        synchronized (lock) {
            return handshakeReady;
        }
    }

    String failReason() {
        synchronized (lock) {
            return failReason;
        }
    }

    long latencyMs() {
        synchronized (lock) {
            return latencyMs;
        }
    }

    /** 本会话是否仍当前（运行中且快照未被替换）——旧代次线程循环条件。 */
    boolean isCurrent(Session candidate) {
        synchronized (lock) {
            return isCurrentLocked(candidate);
        }
    }

    /** 发布本会话的 socket（仅当本会话仍当前），供停止路径关闭 connect 中的 socket。 */
    void publishSocket(Session candidate, Socket published) {
        synchronized (lock) {
            if (isCurrentLocked(candidate)) {
                socket = published;
            }
        }
    }

    /** 仅当传入 socket 正是当前连接时才清空（防止旧会话误清新会话的连接）。 */
    void clearSocketIfOwn(Socket owned) {
        synchronized (lock) {
            if (owned != null && socket == owned) {
                socket = null;
            }
        }
    }

    /** 仅当本会话仍当前才写失败原因（防止旧会话覆盖新会话的原因）。 */
    void recordFailReason(Session candidate, String reason) {
        synchronized (lock) {
            if (isCurrentLocked(candidate)) {
                failReason = reason;
            }
        }
    }

    /**
     * HelloAck 成功后：置握手就绪、重置 RTT、清空失败原因——三写在同一临界区
     * 内完成且带会话身份校验（评审 round 3 阻塞 1：HelloAck 后的 RTT 重置必须
     * 锁内校验身份）。返回本会话是否仍当前（调用方据此决定是否刷新 UI）。
     */
    boolean markHandshakeReady(Session candidate) {
        synchronized (lock) {
            if (!isCurrentLocked(candidate)) {
                return false;
            }
            handshakeReady = true;
            latencyMs = -1;
            failReason = "";
            return true;
        }
    }

    /** 仅当本会话仍当前才清握手标记（重连前/失败路径的清理）。 */
    void markHandshakeDown(Session candidate) {
        synchronized (lock) {
            if (isCurrentLocked(candidate)) {
                handshakeReady = false;
            }
        }
    }

    /**
     * Pong 样本更新：RTT 与成功时间在同一临界区内写入且带会话身份校验（评审
     * round 3 阻塞 1：Pong 后的 RTT/成功时间更新必须锁内校验身份）。返回本会话
     * 仍当前且 RTT 有变化时为 true（调用方据此决定是否刷新 UI）。
     */
    boolean recordPong(Session candidate, long rttMs) {
        synchronized (lock) {
            if (!isCurrentLocked(candidate)) {
                return false;
            }
            long previous = latencyMs;
            latencyMs = rttMs;
            lastSuccessElapsedMs = elapsedClock.getAsLong();
            return previous != rttMs;
        }
    }

    /** 距最近一次健康成功的毫秒数（超时停机判定读取；时钟可注入，单测确定）。 */
    long elapsedSinceLastSuccessMs() {
        synchronized (lock) {
            return elapsedClock.getAsLong() - lastSuccessElapsedMs;
        }
    }

    /**
     * 超时停机执行点复核（评审 round 3 阻塞 1 / round 4 阻塞 2）：期望会话仍
     * 当前且会话代次与实时网络代次一致才允许停机——调用方必须在与
     * NetworkRecoveryPolicy 代次推进互斥的临界区内读取实时代次传入；新会话已
     * 发布或代次已推进（网络恢复/取消接管）时，旧 watchdog 的停机任务必须跳过，
     * 绝不触发无守卫停机、绝不误设手动停止标志或取消新网络恢复。纯查询：不
     * 改变状态；生产停机路径使用 claimTimeoutStop 的单临界区「复核+摘除」原子
     * 认领（消除核对与摘除之间的 TOCTOU 窗口）。
     */
    boolean canExecuteTimeoutStop(Session expected, long liveGeneration) {
        synchronized (lock) {
            return running && expected != null && session == expected
                    && session.generation == liveGeneration;
        }
    }

    /**
     * 超时停机单临界区认领（评审 round 5 阻塞 1）：在**同一次**锁临界区内完成
     * 资格复核与原子作废摘除——期望会话仍当前、会话代次与实时网络代次一致、
     * 超时条件仍成立（elapsedClock 重读 >= timeoutThresholdMs），全部通过才执行
     * beginStop 同款捕获并作废（会话/线程/socket/待认领测速请求/测速门），返回
     * StopTargets；任一条件不满足返回 null 且**不改变任何状态**。调用方在与
     * NetworkRecoveryPolicy 代次推进互斥的锁临界区内调用（锁内零 I/O），Pong
     * 无法在「超时条件读取」与「会话摘除」之间刷新成功时间；StopTargets 的
     * 关闭/唤醒与 native 清理在锁外、同一 executor 任务内执行。
     */
    StopTargets claimTimeoutStop(Session expected, long liveGeneration, long timeoutThresholdMs) {
        synchronized (lock) {
            if (!running || expected == null || session != expected
                    || session.generation != liveGeneration) {
                return null;
            }
            if (elapsedClock.getAsLong() - lastSuccessElapsedMs < timeoutThresholdMs) {
                // 超时条件已不成立（核对与认领之间健康又恢复成功）：放弃认领。
                return null;
            }
            return captureAndInvalidateLocked();
        }
    }

    /** 服务级 RTT 复位（teardown/重建路径），与原 tunnelLatencyMs = -1 语义一致。 */
    void resetLatency() {
        synchronized (lock) {
            latencyMs = -1;
        }
    }

    // ---- 测速：会话绑定认领与操作身份（评审 round 3 阻塞 1 / round 4 阻塞 1）----

    /**
     * 排入测速请求并绑定到 boundSession（评审 round 4 阻塞 1）：同一锁内校验
     * 「绑定会话仍当前」，通过才入队（预约与入队原子）；会话已过期返回 false
     * 且请求不入队——过期请求不再占用 control executor 一整个测速超时，调用方
     * 应立即置失败该请求。
     */
    boolean offerSpeedTest(Object request, Session boundSession) {
        synchronized (lock) {
            if (!isCurrentLocked(boundSession)) {
                return false;
            }
            pendingSpeedTest = request;
            pendingSpeedTestSession = boundSession;
            // 立即唤醒正在等待下一心跳周期的健康线程，避免测速启动空等最多 5 秒。
            lock.notifyAll();
            return true;
        }
    }

    /**
     * 等待下一心跳周期；期间若有绑定到本会话的待认领测速请求或会话被停止，
     * 立即返回，不再空等完整个心跳间隔。
     */
    void waitForNextHeartbeatOrSpeedTest(Session candidate, long intervalMs) {
        if (intervalMs <= 0) {
            return;
        }
        long deadlineMs = elapsedClock.getAsLong() + intervalMs;
        synchronized (lock) {
            while (isCurrentLocked(candidate) && !hasPendingSpeedTestLocked(candidate)) {
                long remainingMs = deadlineMs - elapsedClock.getAsLong();
                if (remainingMs <= 0) {
                    return;
                }
                try {
                    lock.wait(Math.min(500L, remainingMs));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean hasPendingSpeedTestLocked(Session candidate) {
        return pendingSpeedTest != null && pendingSpeedTestSession == candidate;
    }

    /**
     * 尝试占用测速门（评审 round 4 阻塞 1）：同一锁内校验「本会话仍当前」且
     * 「门空闲」，成功才签发身份令牌；会话已过期（被替换/停止）或门被占用返回
     * null——旧线程不能占用新会话的测速门。
     */
    SpeedTestHandle tryBeginSpeedTest(Session candidate) {
        synchronized (lock) {
            if (!isCurrentLocked(candidate) || speedTestRunning) {
                return null;
            }
            speedTestRunning = true;
            activeSpeedTestHandle = new SpeedTestHandle(candidate, ++speedTestRunId);
            return activeSpeedTestHandle;
        }
    }

    /**
     * 释放测速门（评审 round 4 阻塞 1）：仅当传入身份令牌恰为当前持门者时释放；
     * null 令牌、旧任务令牌、他人令牌一律忽略——旧操作结束不能提前释放新会话
     * 进行中的测速门。
     */
    void endSpeedTest(SpeedTestHandle handle) {
        synchronized (lock) {
            if (handle != null && activeSpeedTestHandle == handle) {
                speedTestRunning = false;
                activeSpeedTestHandle = null;
            }
        }
    }

    /**
     * 会话绑定认领：仅当待认领请求绑定到本会话且本会话仍当前才返回请求；
     * 否则返回 null——旧会话不误认领新会话的请求，请求也不流向错误会话。
     */
    Object claimSpeedTest(Session candidate) {
        synchronized (lock) {
            if (pendingSpeedTest != null && pendingSpeedTestSession == candidate
                    && isCurrentLocked(candidate)) {
                Object request = pendingSpeedTest;
                pendingSpeedTest = null;
                pendingSpeedTestSession = null;
                return request;
            }
            return null;
        }
    }

    /** 按身份清除：仅当传入请求正是待认领请求时移除（竞态安全的取消）。 */
    void clearSpeedTestIfSame(Object request) {
        synchronized (lock) {
            if (pendingSpeedTest == request) {
                pendingSpeedTest = null;
                pendingSpeedTestSession = null;
            }
        }
    }

    boolean isSpeedTestRunning() {
        synchronized (lock) {
            return speedTestRunning;
        }
    }

    /**
     * 停止路径的原子捕获与作废（评审 round 3 阻塞 1 / round 4 阻塞 1）：锁内捕获
     * （会话、绑定线程、socket、待认领测速请求）并清 running/会话/socket/握手
     * 标记，同时作废当前测速操作身份并释放门——此后 endSpeedTest(旧令牌) 不再
     * 匹配（不会影响后继安装的新会话门）。旧健康线程醒来后发现自己会话已作废，
     * 只清理自己的 socket；调用方在锁外只关闭/中断/唤醒捕获到的局部目标。
     */
    StopTargets beginStop() {
        synchronized (lock) {
            return captureAndInvalidateLocked();
        }
    }

    /**
     * 锁内捕获并作废（beginStop / claimTimeoutStop 共用，评审 round 5 阻塞 1）：
     * 调用方必须已持有 lock。捕获会话/绑定线程/socket/待认领测速请求并清
     * running/会话/socket/握手标记/测速门——两路径的摘除语义完全一致。
     */
    private StopTargets captureAndInvalidateLocked() {
        Session current = session;
        Thread thread = current != null ? current.thread : null;
        Socket captured = socket;
        Object pendingRequest = pendingSpeedTest;
        pendingSpeedTest = null;
        pendingSpeedTestSession = null;
        running = false;
        session = null;
        socket = null;
        handshakeReady = false;
        speedTestRunning = false;
        activeSpeedTestHandle = null;
        lock.notifyAll();
        return new StopTargets(current, thread, captured, pendingRequest);
    }

    private boolean isCurrentLocked(Session candidate) {
        return running && session == candidate;
    }
}