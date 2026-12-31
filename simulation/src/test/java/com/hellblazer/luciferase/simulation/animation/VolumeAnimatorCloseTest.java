package com.hellblazer.luciferase.simulation.animation;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.tick.EventEnds;
import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that VolumeAnimator.close() stops the RealTimeController and releases
 * thread-local Kairos bindings across N create-start-close cycles.
 *
 * <p>Note on virtual threads: PrimeMover's RealTimeController uses {@code Thread.ofVirtual()}
 * for its event-loop thread. Virtual threads are NOT visible via
 * {@code Thread.getAllStackTraces()} (platform-thread enumeration only), so we use
 * the controller's {@code getSimulationEnd()} API to assert that {@code stop()} was
 * invoked. The field is 0 until {@code stop()} is called, then set to the simulation
 * end time (always positive).
 *
 * @author hal.hildebrand
 */
class VolumeAnimatorCloseTest {

    /**
     * Expose the underlying RealTimeController for white-box assertions.
     * VolumeAnimator does not expose the controller publicly, so we use a
     * package-private test accessor via {@link VolumeAnimatorTestAccessor}.
     */

    @Test
    void closeCallsStopOnController() throws Exception {
        var animator = new VolumeAnimator("va-close-stop-" + System.nanoTime());
        animator.start();

        // Before close: stop() has not been called, simulationEnd == 0
        var controller = VolumeAnimatorTestAccessor.getController(animator);
        assertEquals(0L, controller.getSimulationEnd(),
                "simulationEnd should be 0 before close()");

        animator.close();

        // After close: stop() was called, simulationEnd > 0
        assertTrue(controller.getSimulationEnd() > 0,
                "close() must call stop(), which sets simulationEnd > 0");
    }

    @Test
    void closeWithoutStartDoesNotThrow() {
        // close() on a never-started animator must be safe (stop() is idempotent
        // in RealTimeController: returns early when running==false, does not set simulationEnd)
        var animator = new VolumeAnimator("va-no-start-" + System.nanoTime());
        assertDoesNotThrow(animator::close);
        assertThrows(IllegalStateException.class, animator::start, "it is closed all the same");
    }

    @Test
    void closeIsIdempotent() throws Exception {
        var animator = new VolumeAnimator("va-idempotent-" + System.nanoTime());
        animator.start();
        assertDoesNotThrow(() -> {
            animator.close();
            animator.close(); // second close must not throw
        });
        assertThrows(IllegalStateException.class, animator::start, "a closed animator does not start again");
    }

    @Test
    void noCumulativeLeakOverNCycles() throws Exception {
        // Create-start-close N animators and verify stop() was called for each
        int n = 5;
        var names = new ArrayList<String>(n);
        for (int i = 0; i < n; i++) {
            var name = "va-cycle-" + i + "-" + System.nanoTime();
            names.add(name);
            com.hellblazer.primeMover.controllers.RealTimeController controller;
            try (var animator = new VolumeAnimator(name)) {
                animator.start();
                var frame = animator.getFrame();
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (frame.getFrameCount() == 0) {   // close() meets a running frame loop
                    assertTrue(System.nanoTime() < deadline, "Cycle " + i + ": no frame ran");
                    Thread.sleep(2);
                }
                controller = VolumeAnimatorTestAccessor.getController(animator);
                assertEquals(0L, controller.getSimulationEnd(),
                        "Cycle " + i + ": simulationEnd should be 0 before close()");
                // try-with-resources calls close() here
            }
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (controller.getSimulationEnd() == 0) {
                assertTrue(System.nanoTime() < deadline, "Cycle " + i + ": the controller was left running");
                Thread.sleep(2);
            }
        }
    }

    @Test
    void tryWithResourcesCompiles() {
        try (var animator = new VolumeAnimator("va-twr-" + System.nanoTime())) {
            assertNotNull(Kairos.queryController(), "the animator binds its controller to this thread");
        }
        assertNull(Kairos.queryController(), "leaving the block closes the animator, which unbinds it");
    }

    /**
     * close() is final: a start() after it is refused. It would start the stopped controller again, its clock back at
     * zero, and Prime-Mover can then lose events and run two at once.
     */
    @Test
    void aClosedAnimatorDoesNotStartAgain() throws Exception {
        var animator = new VolumeAnimator("va-restart-" + System.nanoTime());
        animator.start();
        animator.close();
        assertThrows(IllegalStateException.class, animator::start);
    }

    /** A second start() of a running animator does not add a second chain of frames. */
    @Test
    void startingARunningAnimatorDoesNotDoubleItsFrameRate() throws Exception {
        try (var animator = new VolumeAnimator("va-twice-" + System.nanoTime())) {
            animator.start();
            animator.start();
            var controller = VolumeAnimatorTestAccessor.getController(animator);
            var frame = animator.getFrame();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (frame.getFrameCount() < 60) {
                assertTrue(System.nanoTime() < deadline, "frames: " + frame.getFrameCount());
                Thread.sleep(2);
            }
            var frames = frame.getFrameCount();
            var simulatedMs = controller.getCurrentTime() / 1_000_000;

            // One chain draws a frame per 10 ms of simulated time; two draw two. The margin covers the reads being apart
            assertTrue(frames * 10 <= simulatedMs * 3 / 2,
                       frames + " frames in " + simulatedMs + " ms of simulated time");
        }
    }

    /** The frame queued before a stop() does not join the chain the next start() begins. */
    @Test
    void stopThenStartLeavesOneChainOfFrames() throws Exception {
        try (var animator = new VolumeAnimator("va-stop-start-" + System.nanoTime())) {
            var controller = VolumeAnimatorTestAccessor.getController(animator);
            var frame = animator.getFrame();
            animator.start();
            awaitFrames(frame, 5);

            frame.stop();
            animator.start();
            var framesAtRestart = frame.getFrameCount();
            var msAtRestart = controller.getCurrentTime() / 1_000_000;
            awaitFrames(frame, framesAtRestart + 60);
            var frames = frame.getFrameCount() - framesAtRestart;
            var simulatedMs = controller.getCurrentTime() / 1_000_000 - msAtRestart;

            assertTrue(frames * 10 <= simulatedMs * 3 / 2,
                       frames + " frames in " + simulatedMs + " ms of simulated time");
        }
    }

    /**
     * Two start() calls at once begin one chain of frames: the second finds the animator running. The first is held
     * after it has found the animator idle, until the second has either got as far as that too or is waiting for it.
     */
    @Test
    void concurrentStartsAreOneAtATime() throws Exception {
        try (var animator = new VolumeAnimator("va-concurrent-" + System.nanoTime())) {
            var idleStarts = new AtomicInteger();
            var firstIn = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            animator.onIdleStartForTesting(() -> {
                idleStarts.incrementAndGet();
                firstIn.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            var first = new Thread(animator::start, "first-start");
            var second = new Thread(animator::start, "second-start");
            var threads = ManagementFactory.getThreadMXBean();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            try {
                first.start();
                assertTrue(firstIn.await(60, TimeUnit.SECONDS));
                second.start();
                // waiting for the first one: blocked on a lock it holds, not on just any lock
                while (idleStarts.get() < 2 && second.isAlive() && !blockedBy(threads, second, first)) {
                    assertTrue(System.nanoTime() < deadline, "state: " + second.getState());
                    Thread.onSpinWait();
                }
            } finally {
                release.countDown();
            }
            assertTrue(first.join(Duration.ofSeconds(60)));
            assertTrue(second.join(Duration.ofSeconds(60)));
            assertEquals(1, idleStarts.get(), "both calls found the animator idle, so each began a chain");
        }
    }

    private static boolean blockedBy(ThreadMXBean threads, Thread waiter, Thread owner) {
        var info = threads.getThreadInfo(waiter.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == owner.threadId();
    }

    /**
     * start() posts the first frame to the animator's own controller, whatever controller the calling thread is bound
     * to: another animator made on the thread has bound its own.
     */
    @Test
    void anAnimatorRunsAndStopsItsOwnFramesAfterAnotherIsMadeOnItsThread() throws Exception {
        try (var first = new VolumeAnimator("va-first-" + System.nanoTime());
             var second = new VolumeAnimator("va-second-" + System.nanoTime())) {
            var binding = Kairos.queryController();
            assertSame(VolumeAnimatorTestAccessor.getController(second), binding);

            first.start();

            assertSame(binding, Kairos.queryController(), "start() leaves the caller's binding as it was");
            awaitFrames(first.getFrame(), 3);
            var controller = VolumeAnimatorTestAccessor.getController(first);
            first.close();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (controller.getSimulationEnd() == 0) {
                assertTrue(System.nanoTime() < deadline, "the controller was left running");
                Thread.sleep(2);
            }
        }
    }

    /**
     * Prime-Mover's stop() does not wait for the frame being evaluated. close() stops the controller only once the
     * frame is over, and the frame does not fail.
     */
    @Test
    void closeUnderAFrameThrowsNothingOnItsThread() throws Exception {
        var inFrame = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var held = new AtomicBoolean();
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var handler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
        var testThread = Thread.currentThread();
        try {
            var animator = new VolumeAnimator("va-held-" + System.nanoTime());
            animator.setClock(new Clock() {
                @Override
                public long currentTimeMillis() {
                    return Clock.system().currentTimeMillis();
                }

                @Override
                public long nanoTime() {
                    if (Thread.currentThread() != testThread && held.compareAndSet(false, true)) {
                        inFrame.countDown();
                        try {
                            release.await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return Clock.system().nanoTime();
                }
            });
            animator.start();
            assertTrue(inFrame.await(60, TimeUnit.SECONDS));
            var controller = VolumeAnimatorTestAccessor.getController(animator);
            var ends = EventEnds.of(controller); // of the held frame
            try {
                animator.close(); // gives up waiting: the frame is held
                assertEquals(0L, controller.getSimulationEnd(), "not stopped under the frame");
            } finally {
                release.countDown();
            }
            ends.await();
            assertEquals(List.of(), ends.failures(), "the held frame ran to its end without throwing");
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (controller.getSimulationEnd() == 0) {
                assertTrue(System.nanoTime() < deadline, "the controller was left running");
                Thread.sleep(2);
            }
            assertEquals(List.of(), uncaught);
        } finally {
            release.countDown();
            Thread.setDefaultUncaughtExceptionHandler(handler);
        }
    }

    /** A frame that throws posts no next one: the next start() begins a new chain instead of doing nothing. */
    @Test
    void startAfterAFrameThrewDrawsFramesAgain() throws Exception {
        var thrown = new AtomicBoolean();
        var testThread = Thread.currentThread();
        try (var animator = new VolumeAnimator("va-threw-" + System.nanoTime())) {
            animator.setClock(new Clock() {
                @Override
                public long currentTimeMillis() {
                    return Clock.system().currentTimeMillis();
                }

                @Override
                public long nanoTime() {
                    if (Thread.currentThread() != testThread && thrown.compareAndSet(false, true)) {
                        throw new IllegalStateException("the frame fails");
                    }
                    return Clock.system().nanoTime();
                }
            });
            var ends = EventEnds.of(VolumeAnimatorTestAccessor.getController(animator));
            animator.start();
            ends.await();
            assertEquals(1, ends.failures().size(), "the premise: the frame threw");
            var frames = animator.getFrame().getFrameCount();

            animator.start();

            awaitFrames(animator.getFrame(), frames + 3);
        }
    }

    /** close() unbinds its own controller only: a binding another animator has made on the thread since stays. */
    @Test
    void closeLeavesAnotherAnimatorsBinding() {
        var first = new VolumeAnimator("va-closing-" + System.nanoTime());
        try (var second = new VolumeAnimator("va-bound-" + System.nanoTime())) {
            var binding = Kairos.queryController();

            first.close();

            assertSame(binding, Kairos.queryController(), "the second animator's binding was cleared");
        }
        assertNull(Kairos.queryController(), "the second animator unbinds its own when it closes");
    }

    private static void awaitFrames(VolumeAnimator.AnimationFrame frame, long frames) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (frame.getFrameCount() < frames) {
            assertTrue(System.nanoTime() < deadline, "frames: " + frame.getFrameCount());
            Thread.sleep(2);
        }
    }

    /** A close on the controller's thread before the first frame cannot wait there for that frame. */
    @Test
    void closeOnTheControllersThreadBeforeTheFirstFrameDoesNotWaitForIt() throws Exception {
        var animator = new VolumeAnimator("va-early-close-" + System.nanoTime());
        var controller = VolumeAnimatorTestAccessor.getController(animator);
        animator.setStopWaitForTesting(Duration.ofSeconds(120));
        var returned = new CountDownLatch(1);
        try {
            controller.start();

            controller.submit(() -> {
                animator.start(); // queues the first frame, which runs only once this event has returned
                animator.close();
                returned.countDown();
            });

            assertTrue(returned.await(60, TimeUnit.SECONDS), "close() held the controller's thread");
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (controller.getSimulationEnd() == 0) {
                assertTrue(System.nanoTime() < deadline, "the controller was left running");
                Thread.sleep(2);
            }
            assertEquals(0, animator.getFrame().getFrameCount());
        } finally {
            Kairos.setController(null); // the constructor bound it here
        }
    }

    /** A frame that throws ends its chain, so close() has nothing left to wait for. */
    @Test
    void closeDoesNotWaitForAFrameThatThrew() throws Exception {
        var animator = new VolumeAnimator("va-failed-frame-" + System.nanoTime());
        try {
            var controller = VolumeAnimatorTestAccessor.getController(animator);
            var testThread = Thread.currentThread();
            animator.setClock(new Clock() {
                @Override
                public long currentTimeMillis() {
                    return Clock.system().currentTimeMillis();
                }

                @Override
                public long nanoTime() {
                    if (Thread.currentThread() != testThread) {
                        throw new IllegalStateException("the frame fails");
                    }
                    return Clock.system().nanoTime();
                }
            });
            animator.setStopWaitForTesting(Duration.ofSeconds(120));
            var ends = EventEnds.of(controller);
            animator.start();
            ends.await();
            assertEquals(1, ends.failures().size());
            var closed = new CountDownLatch(1);

            Thread.ofVirtual().start(() -> {
                animator.close();
                closed.countDown();
            });

            assertTrue(closed.await(60, TimeUnit.SECONDS), "close() waited for the frame that threw");
            assertTrue(controller.getSimulationEnd() > 0, "the controller was stopped");
        } finally {
            Kairos.setController(null); // the constructor bound it here
        }
    }

    /**
     * The events of a controller share a thread. close() made in a later one than start() leaves that event the binding
     * it posts through.
     */
    @Test
    void closeInALaterEventThanStartLeavesThatEventItsBinding() throws Exception {
        var animator = new VolumeAnimator("va-later-close-" + System.nanoTime());
        try {
            var controller = VolumeAnimatorTestAccessor.getController(animator);
            var startedOn = new AtomicReference<Thread>();
            var closedOn = new AtomicReference<Thread>();
            var bound = new AtomicReference<Controller>();
            var closed = new CountDownLatch(1);
            controller.start();

            controller.submit(() -> {
                startedOn.set(Thread.currentThread());
                animator.start();
            });
            controller.submit(() -> {
                closedOn.set(Thread.currentThread());
                animator.close();
                bound.set(Kairos.queryController());
                closed.countDown();
            });

            assertTrue(closed.await(60, TimeUnit.SECONDS));
            assertSame(startedOn.get(), closedOn.get(), "the premise: both events ran on one thread");
            assertSame(controller, bound.get(), "close() took the binding from the event that called it");
        } finally {
            Kairos.setController(null); // the constructor bound it here
        }
    }

    /**
     * The constructor binds the animator's controller to the thread that calls it. An event of another controller that
     * builds an animator is not thereby taken for an event of the animator's controller: close() made in it waits for
     * the frames, stops the controller before it returns, and takes the binding off.
     */
    @Test
    void closeInTheEventOfAnotherControllerThatBuiltTheAnimatorWaitsForItsFrames() throws Exception {
        var other = new RealTimeController("va-others-event");
        var stoppedAt = new AtomicReference<Long>();
        var bound = new AtomicReference<Controller>();
        var closed = new CountDownLatch(1);
        other.start();
        try {
            other.submit(() -> {
                var animator = new VolumeAnimator("va-built-in-others-event-" + System.nanoTime());
                var controller = (RealTimeController) Kairos.queryController(); // the constructor bound it
                animator.setStopWaitForTesting(Duration.ofSeconds(120));
                animator.start();
                animator.close();
                stoppedAt.set(controller.getSimulationEnd());
                bound.set(Kairos.queryController());
                closed.countDown();
            });

            assertTrue(closed.await(60, TimeUnit.SECONDS));
            assertNull(bound.get(), "close() left the binding the constructor made");
            assertTrue(stoppedAt.get() > 0, "close() returned before the controller was stopped");
        } finally {
            other.close();
        }
    }

    /**
     * An event of another controller that has bound the animator's controller itself is not taken for an event of it:
     * close() made there waits for the frames, stops the controller before it returns, and takes the binding off.
     */
    @Test
    void closeInAnotherControllersEventThatHasThisOneBoundWaitsForItsFrames() throws Exception {
        var other = new RealTimeController("va-others-event-bound");
        var animator = new VolumeAnimator("va-bound-in-others-event-" + System.nanoTime());
        var controller = VolumeAnimatorTestAccessor.getController(animator);
        animator.setStopWaitForTesting(Duration.ofSeconds(120));
        var stoppedAt = new AtomicReference<Long>();
        var bound = new AtomicReference<Controller>();
        var closed = new CountDownLatch(1);
        other.start();
        try {
            other.submit(() -> {
                Kairos.setController(controller);
                animator.start();
                animator.close();
                stoppedAt.set(controller.getSimulationEnd());
                bound.set(Kairos.queryController());
                closed.countDown();
            });

            assertTrue(closed.await(60, TimeUnit.SECONDS));
            assertNull(bound.get(), "close() left the binding to its controller");
            assertTrue(stoppedAt.get() > 0, "close() returned before the controller was stopped");
        } finally {
            Kairos.setController(null); // the constructor bound it here
            other.close();
        }
    }

    /** close() takes off the binding to its own controller only. */
    @Test
    void closeLeavesAnotherControllersBindingAlone() throws Exception {
        var animator = new VolumeAnimator("va-others-binding-" + System.nanoTime());
        var other = new RealTimeController("va-others-binding");
        try {
            Kairos.setController(other);

            animator.close();

            assertSame(other, Kairos.queryController());
        } finally {
            Kairos.setController(null);
            other.close();
        }
    }

    @Test
    void kairosBindingClearedAfterClose() {
        // Kairos.setController is ThreadLocal. After close(), calling thread's binding == null.
        var animator = new VolumeAnimator("va-kairos-" + System.nanoTime());
        animator.start();
        assertNotNull(Kairos.queryController(), "bound while the animator is open");
        animator.close();

        assertNull(Kairos.queryController(),
                "Thread-local Kairos controller must be null after close()");
    }

    @Test
    void kairosNotSetAfterCloseOnCallingThread() throws InterruptedException {
        // Verify the thread that constructed and closed the animator has its binding cleared,
        // while a different thread that never touched it also has null (baseline sanity).
        var callerHadNullAfterClose = new AtomicBoolean(false);

        var t = new Thread(() -> {
            var animator = new VolumeAnimator("va-thread-kairos-" + System.nanoTime());
            animator.start();
            var boundWhileOpen = Kairos.queryController() != null;
            animator.close();
            callerHadNullAfterClose.set(boundWhileOpen && Kairos.queryController() == null);
        });
        t.start();
        t.join(60_000);
        assertFalse(t.isAlive(), "thread did not finish");

        assertTrue(callerHadNullAfterClose.get(),
                "Kairos binding on the animator's thread must be set while open and null after close()");
    }
}
