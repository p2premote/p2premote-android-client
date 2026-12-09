package top.p2premote.android;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 停止认领与建链入队共用恢复策略的监视器。 */
final class StopClaimGate {
    /** 服务为每个 (startId, generation) 绑定创建一个实例，同代次恢复重试沿用该实例。 */
    static final class Owner {
        final int startId;
        final long generation;

        Owner(int startId, long generation) {
            this.startId = startId;
            this.generation = generation;
        }
    }

    private final NetworkRecoveryPolicy policy;
    private final Executor executor;
    private final Set<Owner> claimed = new HashSet<>();

    StopClaimGate(NetworkRecoveryPolicy policy, Executor executor) {
        this.policy = policy;
        this.executor = executor;
    }

    /** 在锁内绑定、取消并入队，返回由调用方在锁外执行的信令取消操作。 */
    Runnable enqueueStop(Supplier<Owner> currentOwner, Supplier<Runnable> cancel,
                         Consumer<Owner> stop) {
        synchronized (policy) {
            Owner owner = currentOwner.get();
            if (!claimed.add(owner)) {
                return null;
            }
            Runnable cancelSignal = cancel.get();
            try {
                executor.execute(() -> {
                    try {
                        stop.accept(owner);
                    } finally {
                        release(owner);
                    }
                });
            } catch (RejectedExecutionException e) {
                claimed.remove(owner);
                throw e;
            }
            return cancelSignal;
        }
    }

    HealthSessionController.StopTargets claimTimeoutStop(Owner owner,
                                                         HealthSessionController controller,
                                                         HealthSessionController.Session expected,
                                                         long timeoutThresholdMs,
                                                         Runnable onClaimed) {
        synchronized (policy) {
            if (claimed.contains(owner)) {
                return null;
            }
            HealthSessionController.StopTargets targets =
                    controller.claimTimeoutStop(expected, policy.generation(), timeoutThresholdMs);
            if (targets != null) {
                claimed.add(owner);
                onClaimed.run();
            }
            return targets;
        }
    }

    void release(Owner owner) {
        synchronized (policy) {
            claimed.remove(owner);
        }
    }
}
