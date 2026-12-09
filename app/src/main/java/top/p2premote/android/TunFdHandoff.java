package top.p2premote.android;

/**
 * C3：TUN 原 fd 交接边界（纯逻辑类，无 Android 依赖，JVM 单测直接覆盖；
 * 评审 round 2 建议 7 + round 3 项 4）。
 *
 * 所有权契约：Java 侧拥有原 fd 直到 wgStart 调用结束；调用结束后——无论
 * 成功、失败还是抛异常——原 fd 恰被关闭一次，然后返回启动结果或原样重抛
 * 异常。Go 侧（WgStartWithBorrowedTunFd）内部复制该 fd 并独占副本的关闭
 * 责任。本类把「wgStart 调用结束后恰一次关闭原 fd」收敛为单一 finally
 * 出口，不再以 wgRunning 状态反推 fd 归属。
 *
 * 作用域收口（评审 round 3 项 4）：fd 取值（ParcelFileDescriptor.getFd()）
 * 也放进受保护边界内——fdSupplier.getFd() 的调用位于 try 保护之中，取值
 * 抛异常（如 PFD 已关闭）时原 fd 关闭出口仍恰一次执行，从取得 PFD 到
 * 尝试关闭原 fd 的作用域完全闭合。
 *
 * 泛型说明：启动结果类型 R 不受约束——生产环境为 libwgmobile.WgResult，
 * 它是 gobind 代理类（构造函数调 native __New），JVM 单测无法实例化；
 * 单测注入任意类型即可覆盖成功、失败、异常与清理顺序。
 */
final class TunFdHandoff {
    /** fd 取值边界：生产注入 establishedTun::getFd（取值动作在受保护边界内）。 */
    interface FdSupplier {
        int getFd();
    }

    /** wgStart 调用边界：生产注入 Libwgmobile.wgStartWithBorrowedTunFd。 */
    interface WgStartCall<R> {
        R call(int tunFd);
    }

    /** 原 fd 关闭边界：生产注入 ParcelFileDescriptor 关闭（异常记日志吞掉）；单测计数调用。 */
    interface OriginalFdCloser {
        void close();
    }

    private TunFdHandoff() {
    }

    /**
     * 调用 wgStart，随后无条件恰一次关闭原 fd（finally 保证，含 wgStart 或
     * fd 取值抛异常的情形）。返回 wgStart 结果；wgStart 的异常在关闭 fd 后
     * 原样重抛。
     */
    static <R> R start(FdSupplier fdSupplier, WgStartCall<R> wgStartCall, OriginalFdCloser closer) {
        try {
            return wgStartCall.call(fdSupplier.getFd());
        } finally {
            closer.close();
        }
    }
}