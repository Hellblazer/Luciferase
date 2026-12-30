// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import ch.qos.logback.classic.Level;
import com.hellblazer.luciferase.simulation.animation.VolumeAnimator;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.RandomWalkBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.SimulationBubble;
import com.hellblazer.luciferase.simulation.bubble.TestBubbleFactory;
import com.hellblazer.luciferase.simulation.scheduling.CausalRollback;
import com.hellblazer.luciferase.simulation.scheduling.BucketBarrier;
import com.hellblazer.luciferase.simulation.scheduling.BucketScheduler;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.hellblazer.luciferase.simulation.tick.LoadTally.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stop, close and restart while events are queued and running, over and over. The two tests tagged
 * {@code performance-long} too are left out of {@code -Pperformance}, and so of the weekly run: on a throttled laptop
 * (2026-12-30) each took longer than the 60 s guard, where every other test here stayed under half of it. Run them with
 * {@code -Pperformance-long}.
 */
@Tag("performance")
@Timeout(60)
class StopRestartLoadTest {

    private static final int CYCLES = 1_000;

    private final Map<ch.qos.logback.classic.Logger, Level> levels = new HashMap<>();
    /** Every controller a test made, closed after it, whether or not it passed: close() ends its threads. */
    private final Deque<RealTimeController>                 open   = new ArrayDeque<>();

    private RealTimeController closedAfterwards(RealTimeController controller) {
        open.push(controller);
        return controller;
    }

    @BeforeEach
    void quiet() {
        // thousands of injected failures and lifecycle lines; the tallies assert what the logs would say
        for (var name : new String[] { "com.hellblazer.primeMover", "com.hellblazer.luciferase" }) {
            var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(name);
            levels.put(logger, logger.getLevel());
            logger.setLevel(Level.OFF);
        }
    }

    @AfterEach
    void restore() throws Exception {
        while (!open.isEmpty()) {
            open.pop().close();
        }
        levels.forEach(ch.qos.logback.classic.Logger::setLevel);
        Kairos.setController(null);
    }

    private static void out(String format, Object... args) {
        System.out.println("R3|" + String.format(format, args));
    }

    private static void spin(long nanos) {
        var end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    /** Post a mixed load on the controller bound to this thread. */
    private static void load(Loader loader, boolean blocking) {
        for (int i = 0; i < 4; i++) {
            loader.work(5);
        }
        loader.churn();
        loader.fail();
        if (blocking) {
            loader.block(2, 20_000);
        }
    }

    private static void assertClosed(RealTimeController controller, LoadTally tally) {
        await(() -> tally.blocked.isEmpty() && tally.running.get() == 0
                    && tally.started.get() == tally.ended.get() + tally.failed.get(),
              () -> "after close: blocked=" + tally.blocked.size() + " running=" + tally.running + " started="
                    + tally.started + " ended=" + tally.ended + " failed=" + tally.failed);
        assertFalse(controller.isRunning());
        assertEquals(tally.started.get(), controller.getTotalEvents(), "events counted and events seen to start");
        assertEquals(0, tally.overlaps.get());
        assertEquals(List.of(), tally.unexpected);
    }

    @Test
    void aRealTimeControllerStopsAndRestartsUnderLoad() throws Exception {
        var controller = closedAfterwards(new RealTimeController("restart"));
        var tally = new LoadTally();
        controller.addEventListener(tally);
        var random = new Random(1);
        var lateStarts = new AtomicLong();
        Kairos.setController(controller);
        var loader = new Loader();
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            load(loader, true);
            var goal = tally.started.get() + random.nextInt(8);
            controller.start(System.nanoTime() - controller.getCurrentTime()); // carry the clock on
            await(() -> tally.started.get() >= goal, () -> "started=" + tally.started + " goal=" + goal);
            controller.stop();
            var atStop = tally.started.get();
            assertFalse(controller.isRunning());
            tally.assertQuiet(controller::getTotalEvents);
            assertTrue(tally.started.get() - atStop <= 1, "events went on starting after stop()");
            lateStarts.addAndGet(tally.started.get() - atStop);
        }
        var blockedBeforeClose = tally.blocked.size();
        controller.close();
        assertClosed(controller, tally);
        out("RealTimeController restart: cycles=%d posted=%d started=%d ended=%d failed=%d cancelled=%d "
            + "blockedAtClose=%d startedAsStopReturned=%d", CYCLES, tally.posted.get(), tally.started.get(),
            tally.ended.get(), tally.failed.get(), tally.cancelled.get(), blockedBeforeClose, lateStarts.get());
    }

    @Test
    void aNewRealTimeControllerIsClosedUnderLoad() throws Exception {
        var random = new Random(2);
        long started = 0, failed = 0, blockedAtClose = 0;
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var controller = closedAfterwards(new RealTimeController("close"));
            var tally = new LoadTally();
            controller.addEventListener(tally);
            Kairos.setController(controller);
            var loader = new Loader();
            loader.block(0, 50_000_000); // first, so that there is a blocked event to close
            load(loader, true);
            var goal = 1 + random.nextInt(8);
            controller.start();
            await(() -> tally.started.get() >= goal, () -> "started=" + tally.started + " goal=" + goal);
            blockedAtClose += tally.blocked.size();
            controller.close();
            assertClosed(controller, tally);
            started += tally.started.get();
            failed += tally.failed.get();
        }
        out("RealTimeController new+close: cycles=%d started=%d failed=%d blockedAtClose=%d", CYCLES, started, failed,
            blockedAtClose);
    }

    @Test
    void aRealTimeControllerIsStoppedFromAListener() throws Exception {
        var controller = closedAfterwards(new RealTimeController("from-listener"));
        var tally = new LoadTally();
        controller.addEventListener(tally);
        var target = new AtomicLong(Long.MAX_VALUE);
        var startedAtStop = new AtomicLong();
        controller.addEventListener(new EventListener() {
            private void over() {
                if (tally.ended.get() + tally.failed.get() >= target.get()) {
                    target.set(Long.MAX_VALUE);
                    controller.stop();
                    startedAtStop.set(tally.started.get());
                }
            }

            @Override
            public void ended(Event event, long time) {
                over();
            }

            @Override
            public void failed(Event event, Throwable failure, long time) {
                over();
            }
        });
        var random = new Random(3);
        Kairos.setController(controller);
        var loader = new Loader();
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            load(loader, true);
            target.set(tally.ended.get() + tally.failed.get() + 1 + random.nextInt(6));
            startedAtStop.set(-1);
            controller.start(System.nanoTime() - controller.getCurrentTime());
            // the callback's record, not isRunning(), which is false before stop() has returned to the callback
            await(() -> startedAtStop.get() >= 0, () -> "not stopped, over=" + (tally.ended.get() + tally.failed.get()));
            assertFalse(controller.isRunning());
            tally.assertQuiet(controller::getTotalEvents);
            assertEquals(startedAtStop.get(), tally.started.get(), "an event started after stop() in the callback");
        }
        controller.close();
        assertClosed(controller, tally);
        out("RealTimeController stop from listener: cycles=%d started=%d ended=%d failed=%d", CYCLES,
            tally.started.get(), tally.ended.get(), tally.failed.get());
    }

    // ---- SimulationBubble ----

    /** Moves entities, counts ticks, and throws on a tick when asked to. */
    private static final class Behavior implements EntityBehavior {
        private final EntityBehavior delegate = new RandomWalkBehavior(7);
        final AtomicLong    calls   = new AtomicLong();
        final AtomicInteger inside  = new AtomicInteger();
        final AtomicInteger overlap = new AtomicInteger();
        volatile long       failAt  = Long.MAX_VALUE;

        @Override
        public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity, EnhancedBubble bubble,
                                        float deltaTime) {
            if (inside.incrementAndGet() != 1) {
                overlap.incrementAndGet();
            }
            try {
                if (calls.incrementAndGet() >= failAt) {
                    failAt = Long.MAX_VALUE;
                    throw new LoadTally.Injected();
                }
                return delegate.computeVelocity(entityId, position, velocity, bubble, deltaTime);
            } finally {
                inside.decrementAndGet();
            }
        }

        @Override
        public float getAoiRadius() {
            return delegate.getAoiRadius();
        }

        @Override
        public float getMaxSpeed() {
            return delegate.getMaxSpeed();
        }
    }

    @Test
    void aSimulationBubbleStopsAndRestartsUnderLoad() throws Exception {
        var behavior = new Behavior();
        var simulation = new SimulationBubble(TestBubbleFactory.createTestBubble(20, new Random(42)), behavior, 1L);
        var controller = closedAfterwards(simulation.getController());
        var tally = new LoadTally();
        controller.addEventListener(tally);
        var random = new Random(4);
        var loader = new Loader();
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var goal = behavior.calls.get() + random.nextInt(60);
            var failing = cycle % 7 == 0;
            if (failing) {
                behavior.failAt = behavior.calls.get() + 1 + random.nextInt(20); // a tick that throws
                Kairos.setController(controller);
                load(loader, false);
                Kairos.setController(null);
            }
            simulation.start();
            if (failing) {
                await(() -> behavior.failAt == Long.MAX_VALUE, () -> "no tick threw, calls=" + behavior.calls);
            } else {
                await(() -> behavior.calls.get() >= goal, () -> "calls=" + behavior.calls + " goal=" + goal);
            }
            simulation.stop();
            var atStop = behavior.calls.get();
            if (cycle % 50 == 1) {
                spin(3_000_000); // a stopped chain does no more work though its controller runs on
                assertEquals(atStop, behavior.calls.get(), "a tick did work after stop()");
            }
        }
        simulation.shutdown();
        await(() -> !controller.isRunning(), () -> "the controller was left running");
        tally.assertQuiet(controller::getTotalEvents);
        assertEquals(0, behavior.overlap.get(), "two ticks at once");
        controller.close();
        out("SimulationBubble stop/start: cycles=%d behaviourCalls=%d started=%d failed=%d", CYCLES,
            behavior.calls.get(), tally.started.get(), tally.failed.get());
    }

    @Test
    void aNewSimulationBubbleIsShutDownUnderLoad() throws Exception {
        var random = new Random(5);
        var bubble = 20;
        long started = 0, failed = 0;
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var behavior = new Behavior();
            var interval = cycle % 100 == 99 ? 100_000L : 1L; // some with the next tick far off
            var simulation = new SimulationBubble(TestBubbleFactory.createTestBubble(bubble, new Random(cycle)),
                                                  behavior, interval);
            var controller = closedAfterwards(simulation.getController());
            var tally = new LoadTally();
            controller.addEventListener(tally);
            if (cycle % 3 == 0) {
                behavior.failAt = 1 + random.nextInt(bubble);
            }
            simulation.start();
            var goal = interval > 1 ? 1 : random.nextInt(60);
            await(() -> behavior.calls.get() >= goal || tally.failed.get() > 0, () -> "calls=" + behavior.calls);
            simulation.shutdown();
            await(() -> !controller.isRunning(), () -> "the controller was left running, " + tally.failed);
            tally.assertQuiet(controller::getTotalEvents);
            assertEquals(0, behavior.overlap.get());
            controller.close();
            started += tally.started.get();
            failed += tally.failed.get();
        }
        out("SimulationBubble new+shutdown: cycles=%d started=%d failedTicks=%d", CYCLES, started, failed);
    }

    @Test
    // 71 s on a throttled laptop, past the guard; the fork count of that run is not recorded. Drop the tag once it
    // is timed well under 60 s on hellmini with -Dtest.forks=4, the fork count weekly-performance.yml uses; not timed
    // there.
    @Tag("performance-long")
    void aSimulationBubbleIsStoppedAndShutDownFromAListener() throws Exception {
        var random = new Random(6);
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var behavior = new Behavior();
            var simulation = new SimulationBubble(TestBubbleFactory.createTestBubble(10, new Random(cycle)), behavior,
                                                  1L);
            var controller = closedAfterwards(simulation.getController());
            var tally = new LoadTally();
            controller.addEventListener(tally);
            var shutdown = cycle % 2 == 0;
            var at = 1 + random.nextInt(5);
            var ticks = new AtomicLong();
            var callsAtStop = new AtomicLong(-1);
            controller.addEventListener(new EventListener() {
                @Override
                public void ended(Event event, long time) {
                    if (ticks.incrementAndGet() == at) {
                        if (shutdown) {
                            simulation.shutdown();
                        } else {
                            simulation.stop();
                        }
                        callsAtStop.set(behavior.calls.get());
                    }
                }
            });
            simulation.start();
            await(() -> callsAtStop.get() >= 0, () -> "the listener did not stop it, ticks=" + ticks);
            if (!shutdown) {
                simulation.shutdown();
            }
            await(() -> !controller.isRunning(), () -> "the controller was left running");
            tally.assertQuiet(controller::getTotalEvents);
            assertEquals(callsAtStop.get(), behavior.calls.get(), "a tick did work after the stop");
            controller.close();
        }
        out("SimulationBubble stop/shutdown from listener: cycles=%d", CYCLES);
    }

    // ---- VolumeAnimator ----

    @Test
    void aVolumeAnimatorStopsAndRestartsItsFramesUnderLoad() throws Exception {
        var animator = new VolumeAnimator("restart");
        var controller = closedAfterwards((RealTimeController) Kairos.queryController());
        var tally = new LoadTally();
        controller.addEventListener(tally);
        var random = new Random(8);
        var loader = new Loader();
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            if (cycle % 3 == 0) {
                load(loader, false);
            }
            var goal = tally.started.get() + random.nextInt(6);
            animator.start();
            await(() -> tally.started.get() >= goal, () -> "started=" + tally.started + " goal=" + goal);
            animator.getFrame().stop();
        }
        animator.close();
        await(() -> !controller.isRunning(), () -> "the controller was left running");
        tally.assertQuiet(controller::getTotalEvents);
        controller.close();
        out("VolumeAnimator frame stop/start: cycles=%d started=%d failed=%d frames=%d", CYCLES, tally.started.get(),
            tally.failed.get(), animator.getFrame().getFrameCount());
    }

    @Test
    // 173 s on a throttled laptop, past the guard; the fork count of that run is not recorded. Drop the tag once it
    // is timed well under 60 s on hellmini with -Dtest.forks=4, the fork count weekly-performance.yml uses; not timed
    // there.
    @Tag("performance-long")
    void aNewVolumeAnimatorIsClosedUnderLoadAndFromAListener() throws Exception {
        var random = new Random(9);
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var animator = new VolumeAnimator("close-" + cycle);
            var controller = closedAfterwards((RealTimeController) Kairos.queryController());
            var tally = new LoadTally();
            controller.addEventListener(tally);
            var fromListener = cycle % 2 == 1;
            var at = 1 + random.nextInt(8);
            var closed = new AtomicLong();
            if (fromListener) {
                controller.addEventListener(new EventListener() {
                    @Override
                    public void ended(Event event, long time) {
                        // after the first frame: see aStopFromAnEventBeforeTheFirstFrameOrPoll for before it
                        if (tally.ended.get() >= at && animator.getFrame().getFrameCount() >= 1
                            && closed.compareAndSet(0, 1)) {
                            animator.close();
                        }
                    }
                });
            }
            load(new Loader(), false);
            animator.start();
            if (fromListener) {
                await(() -> closed.get() == 1, () -> "not closed, ended=" + tally.ended);
            } else {
                await(() -> tally.started.get() >= at, () -> "started=" + tally.started);
                animator.close();
            }
            await(() -> !controller.isRunning(), () -> "the controller was left running");
            tally.assertQuiet(controller::getTotalEvents);
            controller.close();
            Kairos.setController(null);
        }
        out("VolumeAnimator new+close, half from a listener: cycles=%d", CYCLES);
    }

    // ---- BucketScheduler ----

    record Id(String id) implements EntityID {
        @Override
        public String toDebugString() {
            return id;
        }

        @Override
        public int compareTo(EntityID other) {
            return toDebugString().compareTo(other.toDebugString());
        }
    }

    private static BucketScheduler<Id, Object> scheduler(RealTimeController controller, Runnable poll) {
        return new BucketScheduler<>(new CausalRollback<Id, Object>(), new BucketBarrier(Set.of()), bucket -> poll.run(),
                                     bucket -> {
                                     }, controller);
    }

    @Test
    void aBucketSchedulerStopsAndRestartsUnderLoad() throws Exception {
        var controller = closedAfterwards(new RealTimeController("scheduler"));
        var tally = new LoadTally();
        controller.addEventListener(tally);
        var polls = new AtomicLong();
        var failAt = new AtomicLong(Long.MAX_VALUE);
        var scheduler = scheduler(controller, () -> {
            if (polls.incrementAndGet() >= failAt.get()) {
                failAt.set(Long.MAX_VALUE);
                throw new LoadTally.Injected();
            }
        });
        var random = new Random(10);
        var loader = new Loader();
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var failing = cycle % 7 == 0;
            var goal = polls.get() + (failing ? 1 : random.nextInt(3));
            if (failing) {
                failAt.set(polls.get() + 1);
                Kairos.setController(controller);
                load(loader, false);
            }
            scheduler.start();
            await(() -> polls.get() >= goal, () -> "polls=" + polls + " goal=" + goal);
            scheduler.stop();
            failAt.set(Long.MAX_VALUE);
        }
        scheduler.shutdown();
        var atShutdown = polls.get();
        controller.stop();
        tally.assertQuiet(controller::getTotalEvents);
        assertEquals(atShutdown, polls.get(), "a poll ran after shutdown()");
        controller.close();
        out("BucketScheduler stop/start: cycles=%d polls=%d started=%d failed=%d", CYCLES, polls.get(),
            tally.started.get(), tally.failed.get());
    }

    @Test
    void aNewBucketSchedulerIsShutDownUnderLoadAndFromAListener() throws Exception {
        var random = new Random(11);
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            var controller = closedAfterwards(new RealTimeController("scheduler-" + cycle));
            var tally = new LoadTally();
            controller.addEventListener(tally);
            var polls = new AtomicLong();
            var fails = cycle % 5 == 0;
            var scheduler = scheduler(controller, () -> {
                if (polls.incrementAndGet() == 2 && fails) {
                    throw new LoadTally.Injected();
                }
            });
            var fromListener = cycle % 2 == 1;
            var at = 1 + random.nextInt(4);
            var down = new AtomicLong(-1);
            if (fromListener) {
                controller.addEventListener(new EventListener() {
                    @Override
                    public void ended(Event event, long time) {
                        if (tally.ended.get() >= at && polls.get() >= 1 && down.get() < 0) {
                            scheduler.shutdown();
                            down.set(polls.get());
                        }
                    }
                });
            }
            Kairos.setController(controller);
            load(new Loader(), false);
            scheduler.start();
            if (fromListener) {
                await(() -> down.get() >= 0, () -> "not shut down, ended=" + tally.ended);
            } else {
                var goal = random.nextInt(3);
                await(() -> polls.get() >= goal, () -> "polls=" + polls);
                scheduler.shutdown();
                down.set(polls.get());
            }
            controller.stop(); // the owner's: shutdown() left no poll of its own queued
            tally.assertQuiet(controller::getTotalEvents);
            assertEquals(down.get(), polls.get(), "a poll ran after shutdown()");
            controller.close();
            Kairos.setController(null);
        }
        out("BucketScheduler new+shutdown, half from a listener: cycles=%d", CYCLES);
    }

    /**
     * A shutdown or close made on the controller's thread before the chain has had an event run cannot be waited for
     * there: the call returns at once, well inside the two seconds it would wait anywhere else, and everything ends.
     */
    @Test
    void aStopFromAnEventBeforeTheFirstFrameOrPoll() throws Exception {
        for (var kind : new String[] { "BucketScheduler.shutdown", "VolumeAnimator.close" }) {
            var took = new AtomicLong();
            var tally = new LoadTally();
            RealTimeController controller;
            Runnable start;
            Runnable stop;
            var polls = new AtomicLong();
            if (kind.startsWith("Bucket")) {
                controller = closedAfterwards(new RealTimeController("early"));
                var scheduler = scheduler(controller, polls::incrementAndGet);
                start = scheduler::start;
                stop = scheduler::shutdown;
            } else {
                var animator = new VolumeAnimator("early");
                controller = closedAfterwards((RealTimeController) Kairos.queryController());
                start = animator::start;
                stop = animator::close;
            }
            controller.addEventListener(tally);
            var down = new AtomicLong();
            controller.addEventListener(new EventListener() {
                @Override
                public void ended(Event event, long time) {
                    if (down.get() == 0) {
                        var began = System.nanoTime();
                        stop.run();
                        took.set(System.nanoTime() - began);
                        down.set(1);
                    }
                }
            });
            Kairos.setController(controller);
            new Loader().work(0); // queued before the first poll or frame
            start.run();
            await(() -> down.get() == 1, () -> "not stopped");
            if (kind.startsWith("Bucket")) {
                controller.stop();
                assertEquals(0, polls.get());
            } else {
                await(() -> !controller.isRunning(), () -> "the controller was left running");
            }
            tally.assertQuiet(controller::getTotalEvents);
            controller.close();
            Kairos.setController(null);
            out("%s from a listener before the first event of its chain: held the thread %d ms", kind,
                took.get() / 1_000_000);
            assertTrue(took.get() < TimeUnit.SECONDS.toNanos(1),
                       kind + " waited on the controller's own thread for " + took.get() / 1_000_000 + " ms");
        }
    }

    @Entity
    public static class Loader {
        private final Random random = new Random(99);

        public void work(int hops) {
            spin(2_000);
            if (hops > 0) {
                Kronos.sleep(random.nextInt(200_000));
                this.work(hops - 1);
            }
        }

        public void fail() {
            spin(1_000);
            throw new LoadTally.Injected();
        }

        public void block(int hops, long nanos) {
            Kronos.blockingSleep(nanos);
            if (hops > 0) {
                this.block(hops - 1, nanos);
            }
        }

        /** Post an event and cancel it, then post the one that stays. */
        public void churn() {
            var doomed = Kronos.eventOf(10_000_000, () -> this.work(0));
            doomed.cancel();
            Kronos.eventOf(50_000, () -> this.work(0));
        }
    }
}
