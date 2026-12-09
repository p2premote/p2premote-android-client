package top.p2premote.android;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public final class StopClaimGateTest {
    private final NetworkRecoveryPolicy policy = new NetworkRecoveryPolicy(1500L);
    private final Queue<Runnable> nativeTasks = new ArrayDeque<>();
    private final HealthSessionController controller = new HealthSessionController(() -> 0L);
    private final StopClaimGate gate = new StopClaimGate(policy, nativeTasks::add);
    private final StopClaimGate.Owner first = new StopClaimGate.Owner(1, policy.generation());

    private HealthSessionController.Session installSession() {
        controller.beginTunnelAttempt(first.generation);
        HealthSessionController.Session session = new HealthSessionController.Session(
                first.generation, 7L, "100.99.71.38", 41119);
        assertTrue(controller.install(session));
        return session;
    }

    @Test
    public void failedWatchdogClaimDoesNotSwallowLaterStop() {
        HealthSessionController.Session session = installSession();
        policy.cancel();

        assertNull(gate.claimTimeoutStop(first, controller, session, 0L,
                () -> { throw new AssertionError("superseded watchdog claimed stop"); }));
        gate.enqueueStop(() -> first, () -> null, owner -> assertSame(first, owner));

        assertEquals(1, nativeTasks.size());
        nativeTasks.remove().run();
    }

    @Test
    public void explicitStopAndWatchdogCoalesceForTheSameOwner() {
        HealthSessionController.Session session = installSession();
        AtomicBoolean watchdogClaimed = new AtomicBoolean();
        gate.enqueueStop(() -> first, () -> null, owner -> assertSame(first, owner));
        assertNull(gate.claimTimeoutStop(first, controller, session, 0L,
                () -> watchdogClaimed.set(true)));
        assertFalse(watchdogClaimed.get());
        assertTrue(controller.isRunning());

        nativeTasks.remove().run();
        assertNotNull(gate.claimTimeoutStop(first, controller, session, 0L,
                () -> watchdogClaimed.set(true)));
        assertTrue(watchdogClaimed.get());
        assertFalse(controller.isRunning());
        gate.enqueueStop(() -> first, () -> { throw new AssertionError("duplicate cancellation"); },
                owner -> { throw new AssertionError("duplicate stop"); });
        assertTrue(nativeTasks.isEmpty());
        gate.release(first);
    }

    @Test
    public void revokeOfOldOwnerEnqueuesBeforeConcurrentStart() throws Exception {
        AtomicReference<StopClaimGate.Owner> active = new AtomicReference<>(first);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch starting = new CountDownLatch(1);
        List<String> executed = new ArrayList<>();
        StopClaimGate revokeGate = new StopClaimGate(policy, task -> {
            assertTrue(Thread.holdsLock(policy));
            nativeTasks.add(task);
        });
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<?> revoke = callers.submit(() -> revokeGate.enqueueStop(() -> {
                assertTrue(Thread.holdsLock(policy));
                return active.get();
            }, () -> {
                assertTrue(Thread.holdsLock(policy));
                policy.cancel();
                cancelled.countDown();
                await(starting);
                return null;
            }, owner -> {
                assertSame(first, owner);
                controller.markCancelledForAttempt(owner.generation);
                executed.add("revoke");
            }));
            Future<?> start = callers.submit(() -> {
                await(cancelled);
                starting.countDown();
                synchronized (policy) {
                    active.set(new StopClaimGate.Owner(2, policy.generation()));
                    controller.beginTunnelAttempt(active.get().generation);
                    nativeTasks.add(() -> executed.add("start"));
                }
            });
            revoke.get(5, TimeUnit.SECONDS);
            start.get(5, TimeUnit.SECONDS);

            nativeTasks.remove().run();
            nativeTasks.remove().run();
            assertEquals(List.of("revoke", "start"), executed);
            assertTrue(controller.isAttemptActive(active.get().generation));
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    public void oldQueuedStopDoesNotSwallowStopForTheNewStart() {
        List<StopClaimGate.Owner> stopped = new ArrayList<>();
        gate.enqueueStop(() -> first, () -> { policy.cancel(); return null; }, stopped::add);
        StopClaimGate.Owner next = new StopClaimGate.Owner(2, policy.generation());
        controller.beginTunnelAttempt(next.generation);
        nativeTasks.add(() -> assertFalse(controller.isAttemptActive(next.generation)));
        gate.enqueueStop(() -> next, () -> {
            controller.markCancelled();
            policy.cancel();
            return null;
        }, stopped::add);

        nativeTasks.remove().run(); // 旧停止的 release 不能释放新停止认领。
        gate.enqueueStop(() -> next, () -> { throw new AssertionError("duplicate cancellation"); },
                stopped::add);
        assertEquals(2, nativeTasks.size());
        nativeTasks.remove().run();
        nativeTasks.remove().run();
        assertEquals(List.of(first, next), stopped);
    }

    @Test
    public void distinctOwnersMayShareStartIdOrGeneration() {
        policy.cancel();
        StopClaimGate.Owner recovered = new StopClaimGate.Owner(first.startId, policy.generation());
        StopClaimGate.Owner restarted = new StopClaimGate.Owner(2, recovered.generation);
        List<StopClaimGate.Owner> stopped = new ArrayList<>();
        for (StopClaimGate.Owner owner : List.of(first, recovered, restarted)) {
            gate.enqueueStop(() -> owner, () -> null, stopped::add);
        }
        while (!nativeTasks.isEmpty()) {
            nativeTasks.remove().run();
        }
        assertEquals(List.of(first, recovered, restarted), stopped);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
