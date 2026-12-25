package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.events.EntityUpdateEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An update that arrives while a ghost is being expired or removed keeps the ghost, with the lifecycle entry that
 * will expire it later (Luciferase-8znoq.71). The manager holds the ghost in two places, its own map and the
 * lifecycle machine, so each test stops one thread between the two and runs the other operation there.
 */
@Timeout(60)
class GhostStateManagerExpiryRaceTest {

    private static final StringEntityID ID = new StringEntityID("ghost");

    private final PausingLifecycle  lifecycle = new PausingLifecycle();
    private final GhostStateManager manager   = new GhostStateManager(
        () -> BubbleBounds.fromTetreeKey(TetreeKey.create((byte) 10, 0L, 0L)), 10, lifecycle);

    @Test
    void anUpdateBetweenTheExpiryAndTheRemovalKeepsTheGhost() throws InterruptedException {
        updateAt(1000L);
        lifecycle.pauseAt(Step.EXPIRED);
        var ticker = start(() -> manager.tick(2000L));
        lifecycle.awaitPause();
        var updater = start(() -> updateAt(2000L));
        awaitDoneOrBlockedBy(updater, ticker);
        lifecycle.release();
        join(ticker, updater);

        assertNotNull(manager.getGhost(ID), "the update was lost to the expiry it overtook");
        assertExpiresAfter(2000L);
    }

    @Test
    void aTickDuringAHalfAppliedUpdateKeepsTheGhost() throws InterruptedException {
        updateAt(1000L);
        lifecycle.pauseAt(Step.UPDATE);
        var updater = start(() -> updateAt(2000L));
        lifecycle.awaitPause();
        var ticker = start(() -> manager.tick(2000L));
        awaitDoneOrBlockedBy(ticker, updater);
        lifecycle.release();
        join(updater, ticker);

        assertNotNull(manager.getGhost(ID), "the tick expired a ghost whose update was half applied");
        assertExpiresAfter(2000L);
    }

    @Test
    void anUpdateDuringARemovalLeavesAGhostThatStillExpires() throws InterruptedException {
        updateAt(1000L);
        lifecycle.pauseAt(Step.REMOVE);
        var remover = start(() -> manager.removeGhost(ID));
        lifecycle.awaitPause();
        var updater = start(() -> updateAt(2000L));
        awaitDoneOrBlockedBy(updater, remover);
        lifecycle.release();
        join(remover, updater);

        assertNotNull(manager.getGhost(ID), "the update followed the removal");
        assertExpiresAfter(2000L);
    }

    @Test
    void aRemovalDuringAnUpdateLeavesNoPredictionTrackBehind() throws InterruptedException {
        lifecycle.pauseAt(Step.READ);
        var updater = start(() -> updateAt(1000L));
        lifecycle.awaitPause();
        var remover = start(() -> manager.removeGhost(ID));
        awaitDoneOrBlockedBy(remover, updater);
        lifecycle.release();
        join(updater, remover);

        assertNull(manager.getGhost(ID));
        assertEquals(0, manager.getTrackedPredictionCount(), "a removed ghost was left with a prediction track");
    }

    private void updateAt(long timestamp) {
        manager.updateGhost(UUID.randomUUID(),
                            new EntityUpdateEvent(ID, new Point3f(1f, 1f, 1f), new Point3f(), timestamp, 1L));
    }

    /** The ghost goes once it has been silent for longer than the 500 ms TTL: the lifecycle machine still has it. */
    private void assertExpiresAfter(long lastUpdate) {
        manager.tick(lastUpdate + 501L);
        assertEquals(0, manager.getActiveGhostCount(), "a ghost the lifecycle machine has lost never expires");
    }

    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    private Thread start(Runnable work) {
        return Thread.ofPlatform().daemon().uncaughtExceptionHandler((t, e) -> failure.set(e)).start(work);
    }

    private void join(Thread... threads) throws InterruptedException {
        for (var thread : List.of(threads)) {
            assertTrue(thread.join(java.time.Duration.ofSeconds(10)), "thread did not finish");
        }
        assertNull(failure.get());
    }

    /**
     * Returns once {@code other} has finished, or is blocked on a monitor that the paused {@code holder} owns: true
     * for the second.
     */
    static boolean awaitDoneOrBlockedBy(Thread other, Thread holder) {
        var threads = ManagementFactory.getThreadMXBean();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (other.isAlive()) {
            var info = threads.getThreadInfo(other.threadId());
            if (info != null && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockOwnerId() == holder.threadId()) {
                return true;
            }
            assertTrue(System.nanoTime() < deadline, "the second thread neither finished nor blocked");
            Thread.onSpinWait();
        }
        return false;
    }

    private enum Step { EXPIRED, UPDATE, REMOVE, READ }

    /** Stops the first thread to reach the chosen step until it is released. */
    private static final class PausingLifecycle extends GhostLifecycleStateMachine {
        private final CountDownLatch paused   = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicReference<Step> at = new AtomicReference<>();

        void pauseAt(Step step) {
            at.set(step);
        }

        void awaitPause() throws InterruptedException {
            assertTrue(paused.await(10, TimeUnit.SECONDS), "no thread reached the step");
        }

        void release() {
            released.countDown();
        }

        private void reached(Step step) {
            if (at.compareAndSet(step, null)) {
                paused.countDown();
                try {
                    assertTrue(released.await(30, TimeUnit.SECONDS), "never released");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        }

        @Override
        public List<String> expireStaleGhostsReturningIds(long currentTime) {
            var expired = super.expireStaleGhostsReturningIds(currentTime);
            reached(Step.EXPIRED);
            return expired;
        }

        @Override
        public void onUpdate(String entityId, long timestamp) {
            reached(Step.UPDATE);
            super.onUpdate(entityId, timestamp);
        }

        @Override
        public GhostLifecycleState getLifecycleState(String entityId) {
            reached(Step.READ);
            return super.getLifecycleState(entityId);
        }

        @Override
        public void remove(String entityId) {
            reached(Step.REMOVE);
            super.remove(entityId);
        }
    }
}
