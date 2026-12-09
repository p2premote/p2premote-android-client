package top.p2premote.android;

/**
 * CONNECTED 发布资格判定（纯逻辑、无 Android 依赖，JVM 单测直接覆盖；评审
 * round 5 阻塞 2）：建链流程的最后核对点（阻塞式成功上报返回之后）与发布
 * CONNECTED 之前使用本判定——手动停止标志、实时网络代次、尝试武装状态三者
 * 同时成立才允许发布。
 *
 * 协调契约：ACTION_STOP/onRevoke 同步取消入口立即 markCancelled（解除健康
 * 会话安装武装）+ cancelNetworkRecovery（推进代次、置手动停止标志），不等
 * 排队中的 stopTunnel 执行——建链流程在最后一次代次核对通过后暂停、随后恢复
 * 时，本判定拒绝发布 CONNECTED（调用方走 superseded 清理）；install(session)
 * 的锁内武装/取消/销毁/代次检查是会话安装的原子兜底，撤销或手动停止后的旧
 * 建链绝不可能安装成功或启动健康线程。
 */
final class TunnelConnectEligibility {

    private TunnelConnectEligibility() {
    }

    /**
     * 是否允许发布 CONNECTED：!manualStopRequested && liveGeneration ==
     * expectedGeneration && attemptActive。任一条件不满足即表示本次建链尝试
     * 已被取消或被网络恢复接管，调用方应走 superseded 清理路径。
     */
    static boolean connectAllowed(boolean manualStopRequested, long liveGeneration,
                                  long expectedGeneration, boolean attemptActive) {
        return !manualStopRequested && liveGeneration == expectedGeneration && attemptActive;
    }
}