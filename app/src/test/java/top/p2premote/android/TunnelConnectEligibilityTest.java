package top.p2premote.android;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * TunnelConnectEligibility JVM 单测（评审 round 5 阻塞 2）：CONNECTED 发布资格
 * 判定——手动停止标志、实时代次、尝试武装状态三条件同时成立才允许发布；覆盖
 * 「建链通过最后核对 → ACTION_STOP/onRevoke 同步取消（排队的 stopTunnel 尚未
 * 执行）→ 旧建链恢复拒绝发布 CONNECTED」的顺序回归场景与每个条件的独立拒绝分支。
 */
public final class TunnelConnectEligibilityTest {

    @Test
    public void connectAllowedOnlyWhenAllConditionsHold() {
        assertTrue(TunnelConnectEligibility.connectAllowed(false, 7, 7, true));
        // 手动停止标志已置位（ACTION_STOP/onRevoke/watchdog 超时停机）：拒绝。
        assertFalse(TunnelConnectEligibility.connectAllowed(true, 7, 7, true));
        // 实时代次已推进（cancelNetworkRecovery/网络恢复接管）：拒绝。
        assertFalse(TunnelConnectEligibility.connectAllowed(false, 8, 7, true));
        // 尝试已解除武装（markCancelled/markDestroyed）：拒绝。
        assertFalse(TunnelConnectEligibility.connectAllowed(false, 7, 7, false));
    }

    @Test
    public void connectRejectedAfterSynchronousCancelBeforeQueuedStop() {
        // 评审 round 5 阻塞 2 场景：最后核对点三条件全部成立（允许发布 CONNECTED）
        // → ACTION_STOP/onRevoke 同步取消落地（置手动停止标志、cancelNetworkRecovery
        // 推进代次到 8、markCancelled 解除武装；排队的 stopTunnel 尚未执行）→ 旧
        // 建链恢复：判定拒绝发布 CONNECTED（服务侧抛 RecoverySupersededException
        // 走 superseded 清理，install 的锁内检查为原子兜底）。
        assertTrue(TunnelConnectEligibility.connectAllowed(false, 7, 7, true));
        assertFalse(TunnelConnectEligibility.connectAllowed(true, 8, 7, false));
    }
}