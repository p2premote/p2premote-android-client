package top.p2premote.android;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BooleanSupplier;

/**
 * 隧道状态提交顺序协调器（纯逻辑、无 Android 依赖，JVM 单测直接覆盖提交/交错
 * 顺序；评审 round 6 阻塞 2 / round 7 阻塞 1、2）。
 *
 * 评审 round 7 阻塞 1——共用串行点：协调锁就是 NetworkRecoveryPolicy 实例监视器
 * （networkRecovery）本身。代次推进（observe/confirmUnusable/cancel——全部 policy
 * synchronized 方法）、同步取消失效（ACTION_STOP/onRevoke/onDestroy/
 * beginNetworkRecovery 的取消都经同一监视器）与成功提交（commitConnected）共用
 * 同一个短的零 I/O 串行点：实时资格核对与状态登记在 synchronized(networkRecovery)
 * 内连续完成——网络回调无法在「读代次之后、登记之前」插入代次推进；所有广播/
 * 通知等 I/O 严格留在锁外。锁序：policy 监视器 → controller 锁单向嵌套（资格
 * 核对），policy 方法从不回调本协调器，无环。
 *
 * 评审 round 7 阻塞 2——唯一状态快照与不可变派发快照：registerLocked 在同一提交
 * 临界区内原子更新唯一当前状态快照（current——含单调序号、终态标记、所属代次、
 * state/message 与完整广播载荷）；FIFO 队列条目是完整不可变派发快照（广播/通知
 * 所需全部字段在提交时刻捕获），drain 与直接回放只读快照、绝不混读可变字段。
 * isCurrentCommit(candidate) 判定「该次提交仍为当前有效提交」——调用方（唤醒锁/
 * 流量轮询/install）的副作用受此约束：被后续取消/终态提交替换后，过期的旧建链
 * 不再启动副作用。评审 round 8 阻塞 2a：身份比对之外再核验候选所属代次仍为实时
 * 代次（取消/销毁/恢复都推进代次），杜绝「取消已推进代次但 STOPPED 尚未提交」
 * 时旧 connectedCommit 仍被判有效。
 *
 * 评审 round 8 阻塞 3——所属有效尝试的进度提交 commitForAttempt：中间状态/进度
 * 更新（CONNECTING 等 UPDATE）只有所属有效尝试（未取消/未销毁/代次一致/唯一快照
 * 未处终态）才能提交；已失效尝试的进度提交直接被拒、不改变快照、不入队 UPDATE，
 * 绝不使快照从 STOPPED/FAILED 终态倒退。
 */
final class TunnelStateCommit {

    /**
     * 通知动作（评审 round 7 阻塞 3）：提交条目自带通知动作，主线程单线程 drain
     * 按提交顺序执行前台通知操作——前台通知移除与派发通知同一条串行路径，native
     * 线程绝不直接调用 stopForeground，也不存在跨线程的通知移除标志。
     */
    enum NotificationAction {
        /** 常规更新前台通知（中间状态/CONNECTED/DEGRADED 等）。 */
        UPDATE,
        /** 随 STOPPED 撤销前台通知（stopForeground(true)；净效果与既往「先通知、
          * stopForeground(true) 移除」一致——STOPPED 通知绝不复活）。 */
        DISMISS_FOREGROUND,
        /** 随 FAILED：更新通知内容并退下前台（stopForeground(false)，通知保留，
          * 让用户看到真实失败原因）。 */
        NOTIFY_AND_DETACH
    }

    /**
     * 广播载荷附加字段（评审 round 7 阻塞 2）：broadcastStatus 所需、除 state/
     * message/IP 之外的全部字段——提交时刻捕获，之后不可变。计数/RTT 由 drain 传
     * 快照值；emitStatusOnly 与流量刷新广播传实时值（刷新对象即计数本身）。
     */
    static final class BroadcastPayload {
        final long connectedAtMs;
        final long rxBytes;
        final long txBytes;
        final long latencyMs;
        final boolean tcpRetryRecommended;
        final boolean symmetricNatHelpRecommended;
        final String selectedNetwork;

        BroadcastPayload(long connectedAtMs, long rxBytes, long txBytes, long latencyMs,
                         boolean tcpRetryRecommended, boolean symmetricNatHelpRecommended,
                         String selectedNetwork) {
            this.connectedAtMs = connectedAtMs;
            this.rxBytes = rxBytes;
            this.txBytes = txBytes;
            this.latencyMs = latencyMs;
            this.tcpRetryRecommended = tcpRetryRecommended;
            this.symmetricNatHelpRecommended = symmetricNatHelpRecommended;
            this.selectedNetwork = selectedNetwork;
        }
    }

    /**
     * 单次状态提交：完整不可变派发快照——单调序号、终态标记、所属代次
     * （commitConnected 携带期望代次；无条件提交为 {@link Long#MIN_VALUE}）、
     * state/message/IP 快照、完整广播载荷与通知动作。drain 与直接回放只读它。
     */
    static final class Commit {
        final long sequence;
        final boolean terminal;
        final long generation;
        final String state;
        final String message;
        final String virtualIp;
        final String peerIp;
        final String lan;
        final BroadcastPayload payload;
        final NotificationAction notificationAction;

        Commit(long sequence, boolean terminal, long generation, String state, String message,
               String virtualIp, String peerIp, String lan,
               BroadcastPayload payload, NotificationAction notificationAction) {
            this.sequence = sequence;
            this.terminal = terminal;
            this.generation = generation;
            this.state = state;
            this.message = message;
            this.virtualIp = virtualIp;
            this.peerIp = peerIp;
            this.lan = lan;
            this.payload = payload;
            this.notificationAction = notificationAction;
        }
    }

    /** 协调监视器：NetworkRecoveryPolicy 实例本身（评审 round 7 阻塞 1）——与代次推进/取消同一把锁。 */
    private final NetworkRecoveryPolicy policy;
    private final Deque<Commit> pendingEmits = new ArrayDeque<>();
    /** 唯一当前状态快照（评审 round 7 阻塞 2）：最近一次成功提交；null 表示尚未提交（等价 IDLE）。 */
    private Commit current = null;
    /**
     * 主线程最后已派发的快照（评审 round 10 阻塞 2）：由有序派发器 pollCommit 推进。
     * 回放（emitStatusOnly）与统计刷新（broadcastTrafficRefresh）只读它——绝不读
     * 「已登记但未派发」的 current，杜绝「空 drain 释放锁后、读回放快照前 executor
     * 登记 CONNECTED/STOPPED」导致回放抢先发出 STOPPED、下一次 drain 再发旧
     * CONNECTED → STOPPED 的 stopped → connected → stopped 乱序。
     */
    private Commit lastDispatchedCommit = null;
    private long nextSequence = 0;

    TunnelStateCommit(NetworkRecoveryPolicy policy) {
        this.policy = policy;
    }

    /**
     * 成功提交（建链 CONNECTED 提交点）：在 policy 监视器同一临界区内原子完成
     * 「资格核对 + 唯一当前状态快照更新 + 按提交序号入队有序派发」。eligibility
     * 在锁内执行（调用方保证零 I/O：只读手动停止标志、实时代次、尝试武装状态等
     * 内存状态）；提交前落地的取消/销毁/代次推进使核对失败 → 返回 null 拒绝提交，
     * 零状态变更（绝不入队、快照不变）。expectedGeneration 记入快照（所属代次）。
     */
    Commit commitConnected(BooleanSupplier eligibility, long expectedGeneration,
                           String state, String message,
                           String virtualIp, String peerIp, String lan,
                           BroadcastPayload payload, NotificationAction notificationAction) {
        synchronized (policy) {
            if (!eligibility.getAsBoolean()) {
                return null;
            }
            return registerLocked(expectedGeneration, state, message, virtualIp, peerIp, lan,
                    payload, notificationAction);
        }
    }

    /**
     * 无条件提交（中间状态/取消销毁状态提交）：同一临界区内登记入队——有序派发
     * 保证物理广播顺序与提交顺序一致：绝不出现「先 STOPPED 后被延迟的 CONNECTED
     * 覆盖」。
     */
    Commit commit(String state, String message, String virtualIp, String peerIp, String lan,
                  BroadcastPayload payload, NotificationAction notificationAction) {
        synchronized (policy) {
            return registerLocked(Long.MIN_VALUE, state, message, virtualIp, peerIp, lan,
                    payload, notificationAction);
        }
    }

    /**
     * 唯一当前状态快照（评审 round 7 阻塞 2）：alreadyTerminal、emitStatusOnly 与
     * 流量广播都读取它——绝不读可变字段；一旦快照处于终态，直接回放不得越过终态
     * 再发旧的非终态状态。
     */
    Commit currentCommit() {
        synchronized (policy) {
            return current;
        }
    }

    /**
     * 该次提交是否仍为当前有效提交（评审 round 7 阻塞 2 / round 8 阻塞 2a）：
     * 身份比对（current == candidate）之外，必须再核验候选所属代次仍为实时
     * 代次——取消/销毁/网络恢复入口都经 cancelNetworkRecovery → networkRecovery
     * .cancel()（或 observe/confirmUnusable）推进代次，故「取消已推进代次但 queued
     * STOPPED 尚未提交」时 current 仍是旧 connectedCommit（身份比对为 true），
     * 代次核验将其判为失效。调用方（唤醒锁/流量轮询/install）的副作用受此约束，
     * 过期的旧建链恢复后不再启动副作用。
     */
    boolean isCurrentCommit(Commit candidate) {
        synchronized (policy) {
            if (candidate == null || current != candidate) {
                return false;
            }
            return candidate.generation == policy.generation();
        }
    }

    /**
     * 所属有效尝试的进度提交（评审 round 8 阻塞 3）：中间状态/进度更新
     * （PREPARING/EXCHANGING/PUNCHING/CONNECTING/WAITING_APPROVAL 等 UPDATE 通知）
     * 只有所属有效尝试才能提交——在 synchronized(policy) 同一临界区内核对
     * 「唯一快照未处终态 && 实时代次 == expectedGeneration && attemptValid」，
     * 全部成立才登记入队；任一不满足（旧尝试已被取消/销毁/代次推进，或唯一快照
     * 已处 STOPPED/FAILED 终态）返回 null：不改变快照、不入队、绝不重发 UPDATE
     * 通知使快照从终态倒退。attemptValid 为外部有效性核对（手动停止标志/尝试武装
     * 状态；零 I/O，在 policy 监视器内调用，锁序 policy → controller 单向无环）。
     */
    Commit commitForAttempt(long expectedGeneration, BooleanSupplier attemptValid,
                            String state, String message,
                            String virtualIp, String peerIp, String lan,
                            BroadcastPayload payload, NotificationAction notificationAction) {
        synchronized (policy) {
            if (current != null && current.terminal) {
                // 唯一快照已处终态（STOPPED/FAILED/ABORTED）：旧尝试进度绝不倒退。
                return null;
            }
            if (policy.generation() != expectedGeneration) {
                // 代次已推进（取消/销毁/网络恢复接管）：旧尝试失效。
                return null;
            }
            if (!attemptValid.getAsBoolean()) {
                // 手动停止/销毁/未武装：旧尝试失效。
                return null;
            }
            return registerLocked(expectedGeneration, state, message, virtualIp, peerIp, lan,
                    payload, notificationAction);
        }
    }

    /**
     * 打开新尝试的初始非终态状态（评审 round 9 阻塞 3b）：同一 Service 实例快速重启时，
     * ACTION_START 在打开新尝试时提交初始非终态状态（PREPARING）替换上一轮 STOPPED/
     * FAILED 终态——无条件登记（这是停止所有者主动打开的新尝试，不受旧终态/代次守卫
     * 约束），所属代次记入快照。使新尝试的后续 emitProgress 不被 !current.terminal
     * 拒绝；且服务侧单隧道约束以「当前快照代次 != 本尝试 expectedGeneration」区分
     * 「其他尝试的既有活动隧道」与「本尝试自身打开的初始状态」，不会误拒新尝试。
     */
    Commit openNewAttempt(long generation, String state, String message,
                          String virtualIp, String peerIp, String lan,
                          BroadcastPayload payload, NotificationAction notificationAction) {
        synchronized (policy) {
            return registerLocked(generation, state, message, virtualIp, peerIp, lan,
                    payload, notificationAction);
        }
    }

    /**
     * 锁外：按提交顺序逐个取出提交；队列空返回 null（有序派发器 drain 循环的
     * 终止条件）。取到非空提交时推进 lastDispatchedCommit（评审 round 10 阻塞 2）
     * ——回放/统计刷新只读最后已派发快照。
     */
    Commit pollCommit() {
        synchronized (policy) {
            Commit commit = pendingEmits.pollFirst();
            if (commit != null) {
                lastDispatchedCommit = commit;
            }
            return commit;
        }
    }

    /**
     * 主线程最后已派发的快照（评审 round 10 阻塞 2）：回放/统计刷新只读它——绝不读
     * 「已登记但未派发」的 currentCommit，杜绝空 drain 与读快照之间被 executor 插入
     * CONNECTED/STOPPED 而抢先发出 STOPPED 的乱序。null 表示尚未派发过任何提交。
     */
    Commit lastDispatchedCommit() {
        synchronized (policy) {
            return lastDispatchedCommit;
        }
    }

    private Commit registerLocked(long generation, String state, String message,
                                  String virtualIp, String peerIp, String lan,
                                  BroadcastPayload payload, NotificationAction notificationAction) {
        Commit commit = new Commit(nextSequence++, TunnelState.isTerminal(state), generation,
                state, message, virtualIp, peerIp, lan, payload, notificationAction);
        pendingEmits.addLast(commit);
        current = commit; // 同一临界区内原子更新唯一当前状态快照。
        return commit;
    }
}