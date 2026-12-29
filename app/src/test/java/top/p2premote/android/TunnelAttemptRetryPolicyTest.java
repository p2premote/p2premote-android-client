package top.p2premote.android;

import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TunnelAttemptRetryPolicyTest {
    private static final int CODE_DEVICE_OFFLINE = 1054;

    @Test
    public void shouldRetryAttemptMatchesDesktopRetryClassesAndSignalDisconnect() {
        String[] retryable = {
                ErrorCodes.ConnectionAuthorizeTimeout,
                ErrorCodes.ConnectionAuthorizeUnavailable,
                ErrorCodes.ConnectionPeerPrepareTimeout,
                ErrorCodes.SignalSendTimeout,
                ErrorCodes.SignalSendDisconnected,
                ErrorCodes.SignalSendQueueFull,
                ErrorCodes.SignalReceiveClosed,
                ErrorCodes.TraversalKeyExchangeTimeout,
                ErrorCodes.TraversalCapabilityExchangeTimeout,
                ErrorCodes.TraversalPlanNegotiationTimeout,
                ErrorCodes.TraversalRoundSyncTimeout,
                ErrorCodes.TraversalAddressExchangeTimeout,
                ErrorCodes.TraversalPunchTimeout,
                ErrorCodes.TraversalPunchFailed,
                ErrorCodes.TraversalPunchIoFailed,
                ErrorCodes.TraversalExecutionExhausted,
                ErrorCodes.WireguardHandshakeTimeout,
                ErrorCodes.WireguardHandshakeFailed
        };
        for (String code : retryable) {
            assertTrue("expected retryable: " + code, TunnelAttemptRetryPolicy.shouldRetryAttempt(code));
        }

        String[] terminal = {
                null,
                "",
                ErrorCodes.ConnectionAuthorizeUnauthenticated,
                ErrorCodes.ConnectionAuthorizeForbidden,
                ErrorCodes.ConnectionAuthorizeDailyLimitReached,
                ErrorCodes.ConnectionCompatibilityClientUpgradeRequired,
                ErrorCodes.ConnectionPeerPrepareOffline,
                ErrorCodes.ConnectionPeerPrepareRejected,
                ErrorCodes.ConnectionApprovalDenied,
                ErrorCodes.ConnectionApprovalTimeout,
                ErrorCodes.ConnectionApprovalBusy,
                ErrorCodes.ConnectionExecutionUserCancelled,
                ErrorCodes.ConnectionExecutionPeerCancelled,
                ErrorCodes.SignalSendRejected,
                ErrorCodes.TraversalPlanNegotiationMismatch,
                ErrorCodes.WireguardConfigurePermissionDenied,
                ErrorCodes.WireguardConfigureFailed,
                ErrorCodes.RuntimeExecutionUnclassified
        };
        for (String code : terminal) {
            assertFalse("expected non-retryable: " + code, TunnelAttemptRetryPolicy.shouldRetryAttempt(code));
        }
    }

    @Test
    public void shouldRetryOpenP2PCoversOfflineTransientHttpAndNetworkErrorsOnly() {
        assertTrue(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new ApiClient.ApiException(200, CODE_DEVICE_OFFLINE, "设备不在线",
                        ErrorCodes.ConnectionPeerPrepareOffline), CODE_DEVICE_OFFLINE));
        assertTrue(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new ApiClient.ApiException(503, 503, "服务暂时不可用",
                        ErrorCodes.ConnectionAuthorizeUnavailable), CODE_DEVICE_OFFLINE));
        assertTrue(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new SocketTimeoutException("请求超时"), CODE_DEVICE_OFFLINE));
        assertTrue(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new IOException("connection reset"), CODE_DEVICE_OFFLINE));

        assertFalse(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new ApiClient.ApiException(401, 401, "未登录",
                        ErrorCodes.ConnectionAuthorizeUnauthenticated), CODE_DEVICE_OFFLINE));
        assertFalse(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new ApiClient.ApiException(403, 1003, "已达每日上限",
                        ErrorCodes.ConnectionAuthorizeDailyLimitReached), CODE_DEVICE_OFFLINE));
        assertFalse(TunnelAttemptRetryPolicy.shouldRetryOpenP2P(
                new AppException(ErrorCodes.ConnectionAuthorizeInvalidRequest, "参数无效"),
                CODE_DEVICE_OFFLINE));
    }

    @Test
    public void backoffProgressionAndAttemptSuffixStayBounded() {
        assertEquals(3_000L, TunnelAttemptRetryPolicy.backoffMs(1));
        assertEquals(5_000L, TunnelAttemptRetryPolicy.backoffMs(2));
        assertEquals(8_000L, TunnelAttemptRetryPolicy.backoffMs(3));
        assertEquals(12_000L, TunnelAttemptRetryPolicy.backoffMs(4));
        assertEquals(12_000L, TunnelAttemptRetryPolicy.backoffMs(10));

        assertEquals("", TunnelAttemptRetryPolicy.attemptSuffix(1, 5));
        assertEquals("", TunnelAttemptRetryPolicy.attemptSuffix(1, 1));
        assertEquals("（第 2/5 次尝试）", TunnelAttemptRetryPolicy.attemptSuffix(2, 5));
        assertEquals("（第 5/5 次尝试）", TunnelAttemptRetryPolicy.attemptSuffix(5, 5));
    }
}
