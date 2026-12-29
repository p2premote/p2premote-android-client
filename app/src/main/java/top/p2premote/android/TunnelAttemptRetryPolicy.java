package top.p2premote.android;

import java.io.IOException;
import java.net.SocketTimeoutException;

/**
 * 主动建链的跨 attempt 重试策略（纯逻辑，供 WgvpnService 与 JVM 单测共用）。
 *
 * 对齐桌面端 core/src/error.rs::retry_attempt 与 active_jobs.rs 的跨 attempt 重试语义：
 * - 单次 attempt 内由 TraversalClient 轮询所有候选网络协议；
 * - 若整次 attempt 仍失败且错误属于可重试分类，则由外层退避后生成新的 attempt_id 与
 *   punch_token 重新发起尝试；
 * - 不可重试错误（鉴权/审批拒绝/对端离线/版本不兼容/协议协商不匹配/用户取消等）立即终止。
 */
final class TunnelAttemptRetryPolicy {
    /** 手动初次建链的最大尝试次数（含首次）。 */
    static final int MANUAL_MAX_ATTEMPTS = 5;
    /** 手动建链相邻两次 attempt 之间的渐进退避间隔（毫秒）。 */
    static final long[] MANUAL_RETRY_BACKOFF_MS = {3_000L, 5_000L, 8_000L, 12_000L};

    private TunnelAttemptRetryPolicy() {
    }

    /**
     * 判断建链 attempt 失败后是否允许进入下一次 attempt。
     *
     * 对齐桌面端 retry_attempt：放行 next_attempt 与 next_network_or_attempt；
     * 同时放行 wait_network（例如 SignalSendDisconnected，WS 瞬断时下一次 attempt 会先等 WS 恢复）。
     * 网络切换导致的 ConnectionExecutionNetworkChanged 由 WgvpnService 的 generation 校验
     * 拦截走 superseded 路径，不会进入普通重试分支。
     */
    static boolean shouldRetryAttempt(String errorCode) {
        String retryClass = ErrorCodes.retryClass(errorCode);
        return "next_attempt".equals(retryClass)
                || "next_network_or_attempt".equals(retryClass)
                || "wait_network".equals(retryClass);
    }

    /**
     * 判断 p2p/open 阶段失败是否值得短退避重试。
     *
     * 覆盖：设备列表在线缓存与内存 Hub 实时在线状态的竞态（code=1054）、
     * 服务端 5xx 临时故障、网络超时/瞬断以及明确标记为可重试的错误码；
     * 凭证失效（401/403）和明确业务拒绝一律不重试。
     */
    static boolean shouldRetryOpenP2P(Throwable error, int deviceOfflineCode) {
        if (error == null) {
            return false;
        }
        if (error instanceof ApiClient.ApiException) {
            ApiClient.ApiException api = (ApiClient.ApiException) error;
            if (api.isCredentialError()) {
                return false;
            }
            if (api.code == deviceOfflineCode || api.httpStatus >= 500) {
                return true;
            }
            return shouldRetryAttempt(api.errorCode);
        }
        if (error instanceof AppException) {
            return shouldRetryAttempt(((AppException) error).errorCode);
        }
        return error instanceof SocketTimeoutException || error instanceof IOException;
    }

    /**
     * 计算第 failedAttempt（1-based）次尝试失败后应等待的退避时长（毫秒）。
     */
    static long backoffMs(int failedAttempt) {
        int index = Math.max(0, Math.min(failedAttempt - 1, MANUAL_RETRY_BACKOFF_MS.length - 1));
        return MANUAL_RETRY_BACKOFF_MS[index];
    }

    /**
     * 生成进度文案后缀：首次尝试不加后缀保持简洁，重试时明确展示当前轮次。
     */
    static String attemptSuffix(int attempt, int maxAttempts) {
        if (attempt <= 1 || maxAttempts <= 1) {
            return "";
        }
        return "（第 " + attempt + "/" + maxAttempts + " 次尝试）";
    }
}
