// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.controllers.SimulationController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

        public void sleep(long duration, AtomicReference<Throwable> thrown) {
            try {
                Kronos.sleep(duration);
            } catch (RuntimeException e) {
                thrown.set(e);
            }
        }
    }
}
