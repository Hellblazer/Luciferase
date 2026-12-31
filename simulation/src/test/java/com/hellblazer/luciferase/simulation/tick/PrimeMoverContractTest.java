// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.api.SimulationException;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.controllers.SimulationController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour of Prime-Mover that the simulation module relies on, one test each, so that an upgrade which changes one
 * of them fails here and says which.
 */
@Timeout(60)
class PrimeMoverContractTest {

    private final List<Integer> seen = new CopyOnWriteArrayList<>();

    @AfterEach
    void unbind() {
        Kairos.setController(null);
    }

    @Test
    void eventsAtTheSameTimeRunInPostingOrder() throws Exception {
        var expected = IntStream.range(0, 1_000).boxed().toList();
        var recorder = new Recorder(seen);
        try (var controller = new SimulationController()) {
            Kairos.setController(controller);
            expected.forEach(recorder::record);
            controller.eventLoop();
        }
        assertEquals(expected, seen, "SimulationController");

        seen.clear();
        var last = new CountDownLatch(1);
        try (var controller = new RealTimeController("PrimeMoverContractTest")) {
            Kairos.setController(controller);
            expected.forEach(recorder::record);
            recorder.run(last::countDown);
            controller.start();
            assertTrue(last.await(60, TimeUnit.SECONDS));
        }
        assertEquals(expected, seen, "RealTimeController");
    }

    @Test
    void aRunningSimulationControllerRefusesADirectPostFromAnotherThread() throws Exception {
        var recorder = new Recorder(seen);
        var inEvent = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var controller = new SimulationController()) {
            var run = new FutureTask<Void>(() -> {
                Kairos.setController(controller);
                recorder.run(() -> {
                    inEvent.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                controller.eventLoop();
                return null;
            });
            new Thread(run).start();
            try {
                assertTrue(inEvent.await(60, TimeUnit.SECONDS));
                Kairos.setController(controller);

                assertThrows(IllegalStateException.class, () -> recorder.record(1));
                controller.submit(() -> recorder.record(2)); // the way in from another thread
            } finally {
                release.countDown();
            }
            run.get(60, TimeUnit.SECONDS);
        }
        assertEquals(List.of(2), seen);
    }

    @Test
    void eventLoopRestoresTheControllerBoundBeforeIt() throws Exception {
        try (var run = new SimulationController(); var bound = new SimulationController()) {
            Kairos.setController(run);
            new Recorder(seen).record(1);
            Kairos.setController(bound);

            run.eventLoop();

            assertSame(bound, Kairos.queryController());
        }
        assertEquals(List.of(1), seen);
    }

    @Test
    void aNegativeSleepThrows() throws Exception {
        var thrown = new AtomicReference<Throwable>();
        try (var controller = new SimulationController()) {
            Kairos.setController(controller);
            new Recorder(seen).sleep(-1, thrown);
            controller.eventLoop();
        }
        assertInstanceOf(IllegalArgumentException.class, thrown.get());
    }

    /** ControllerThreads rests on this and the tests below. */
    @Test
    void isCalledFromEventIsTrueInAnEventAlsoAfterItBlockedAndInItsListeners() throws Exception {
        var answers = new CopyOnWriteArrayList<String>();
        try (var controller = new SimulationController()) {
            Kairos.setController(controller);
            controller.addEventListener(new EventListener() {
                @Override
                public void started(Event event, long time) {
                    answers.add("started " + controller.isCalledFromEvent());
                }

                @Override
                public void ended(Event event, long time) {
                    answers.add("ended " + controller.isCalledFromEvent());
                }
            });
            var recorder = new Recorder(seen);
            recorder.sleepBetween(() -> answers.add("before " + controller.isCalledFromEvent()),
                                  () -> answers.add("after " + controller.isCalledFromEvent()));
            assertFalse(controller.isCalledFromEvent(), "the thread that posts");
            controller.eventLoop();
            assertFalse(controller.isCalledFromEvent(), "the thread that called the event loop");
        }
        assertTrue(answers.stream().allMatch(answer -> answer.endsWith("true")), answers.toString());
        assertTrue(answers.containsAll(List.of("before true", "after true", "started true", "ended true")),
                   answers.toString());
    }

    @Test
    void isCalledFromEventDoesNotDependOnTheBoundControllerAndIsFalseOnAThreadAnEventStarted() throws Exception {
        var answers = new CopyOnWriteArrayList<Boolean>();
        try (var controller = new SimulationController(); var other = new SimulationController()) {
            Kairos.setController(other);
            new Recorder(seen).run(() -> {
                // of an event of "other": binding "controller" does not make it one of that
                Kairos.setController(controller);
                answers.add(controller.isCalledFromEvent());
                answers.add(other.isCalledFromEvent());
                var started = Thread.ofVirtual().start(() -> answers.add(other.isCalledFromEvent()));
                try {
                    started.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            other.eventLoop();
        }
        assertEquals(List.of(false, true, false), answers);
    }

    @Test
    void isCalledFromEventIsTrueInAnotherControllersEventWhileAnEventOfThisOneRunsIt() throws Exception {
        var answers = new CopyOnWriteArrayList<Boolean>();
        try (var outer = new SimulationController(); var inner = new SimulationController()) {
            Kairos.setController(outer);
            new Recorder(seen).run(() -> {
                Kairos.setController(inner);
                new Recorder(seen).run(() -> answers.add(outer.isCalledFromEvent()));
                try {
                    inner.eventLoop();
                } catch (SimulationException e) {
                    throw new IllegalStateException(e);
                }
            });
            outer.eventLoop();
        }
        assertEquals(List.of(true), answers);
    }

    /**
     * While an event of one controller closes another, the blocked events of the other end with the answer yes. The
     * event of the other that is running is waited for too, and answers no: today's answer, where the description of
     * {@code isCalledFromEvent()} says yes.
     */
    @Test
    void isCalledFromEventWhileAnEventOfThisControllerClosesAnother() throws Exception {
        var inBlockedEvent = new AtomicReference<Boolean>();
        var inRunningEvent = new AtomicReference<Boolean>();
        var closer = new AtomicReference<Thread>();
        var running = new CountDownLatch(1);
        var answered = new CountDownLatch(1);
        try (var outer = new RealTimeController("PrimeMoverContractTest-closer");
             var closed = new RealTimeController("PrimeMoverContractTest-closed")) {
            var recorder = new Recorder(seen);
            Kairos.setController(closed);
            recorder.sleepBetween(() -> {
            }, () -> {
            }, TimeUnit.HOURS.toNanos(1), () -> inBlockedEvent.set(outer.isCalledFromEvent()));
            recorder.run(() -> {
                running.countDown();
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!isWaitingForTermination(closer.get())) {
                    if (System.nanoTime() > deadline) {
                        return; // leaves inRunningEvent null, which fails the test
                    }
                    Thread.onSpinWait();
                }
                inRunningEvent.set(outer.isCalledFromEvent());
                answered.countDown();
            });
            closed.start();
            assertTrue(running.await(60, TimeUnit.SECONDS));

            outer.start();
            Kairos.setController(outer);
            recorder.run(() -> {
                closer.set(Thread.currentThread());
                try {
                    closed.close();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });

            assertTrue(answered.await(60, TimeUnit.SECONDS), "the closing event did not wait for the running one");
        }
        assertEquals(Boolean.TRUE, inBlockedEvent.get(), "the blocked event, ending");
        assertEquals(Boolean.FALSE, inRunningEvent.get(), "the running event");
    }

    private static boolean isWaitingForTermination(Thread thread) {
        return thread != null && Arrays.stream(thread.getStackTrace())
                                       .anyMatch(frame -> frame.getMethodName().equals("awaitTermination"));
    }

    @Entity
    public static class Recorder {
        private final List<Integer> seen;

        public Recorder(List<Integer> seen) {
            this.seen = seen;
        }

        public void record(int value) {
            seen.add(value);
        }

        public void run(Runnable body) {
            body.run();
        }

        public void sleepBetween(Runnable before, Runnable after) {
            sleepBetween(before, after, 1, () -> {
            });
        }

        /** An event that blocks: {@code last} runs however it ends. */
        public void sleepBetween(Runnable before, Runnable after, long duration, Runnable last) {
            before.run();
            try {
                Kronos.blockingSleep(duration);
                after.run();
            } finally {
                last.run();
            }
        }

        public void sleep(long duration, AtomicReference<Throwable> thrown) {
            try {
                Kronos.sleep(duration);
            } catch (RuntimeException e) {
                thrown.set(e);
            }
        }
    }
}
