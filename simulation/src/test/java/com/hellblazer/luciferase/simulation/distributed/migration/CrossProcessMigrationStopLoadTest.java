// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.distributed.migration;

import ch.qos.logback.classic.Level;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.tick.LoadTally;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static com.hellblazer.luciferase.simulation.tick.LoadTally.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Stop a coordinator while migrations are queued and running, over and over. */
@Tag("performance")
@Timeout(60)
class CrossProcessMigrationStopLoadTest {

    private static final int ENTITIES = 12;

    private ch.qos.logback.classic.Logger logger;
    private Level                         level;
    /** Every coordinator a test made, stopped after it whether or not it passed. */
    private final List<CrossProcessMigration> made = new ArrayList<>();

    @BeforeEach
    void quiet() {
        logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("com.hellblazer");
        level = logger.getLevel();
        logger.setLevel(Level.OFF);
    }

    @AfterEach
    void restore() {
        made.forEach(CrossProcessMigration::stop);
        logger.setLevel(level);
        Kairos.setController(null);
    }

    private final class Cycle {
        final TestClock             clock     = new TestClock(10_000_000L);
        final ClockedBubble         a         = new ClockedBubble(clock);
        final ClockedBubble         b         = new ClockedBubble(clock);
        final AtomicInteger         adds      = new AtomicInteger();
        final CrossProcessMigration migration = new CrossProcessMigration(new IdempotencyStore(60_000L),
                                                                          new MigrationMetrics(),
                                                                          MigrationConfig.defaults());
        final List<CompletableFuture<MigrationResult>> futures = new ArrayList<>();
        final LoadTally             tally     = new LoadTally();

        Cycle(int throwEvery) {
            made.add(migration);
            migration.setClock(clock);
            if (throwEvery > 0) {
                b.onAdd = () -> {
                    if (adds.incrementAndGet() % throwEvery == 0) {
                        throw new Error("injected");
                    }
                };
            }
            for (int i = 0; i < ENTITIES; i++) {
                a.put("e" + i);
            }
        }

        void migrate(EventListener extra) throws Exception {
            var field = CrossProcessMigration.class.getDeclaredField("controller");
            field.setAccessible(true);
            var controller = (RealTimeController) field.get(migration);
            controller.addEventListener(tally); // before anything is posted, so that no event starts unseen
            if (extra != null) {
                controller.addEventListener(extra);
            }
            for (int i = 0; i < ENTITIES; i++) {
                futures.add(migration.migrate(UUID.randomUUID(), "e" + i, a, b));
            }
        }

        void assertStopped() {
            migration.stop(); // again if a listener did it: it must be harmless
            for (var future : futures) {
                assertTrue(future.isDone(), "a caller was left waiting");
            }
            assertFalse(migration.isControllerRunningForTesting(), "the controller was left running");
            assertEquals(0, migration.getActiveEntityCount());
            assertEquals(0, migration.getActiveTransactionCount());
            for (int i = 0; i < ENTITIES; i++) {
                var id = "e" + i;
                assertFalse(migration.isEntityLocked(id), id + " is still locked");
                assertTrue(a.holds(id) ^ b.holds(id), id + " source=" + a.holds(id) + " destination=" + b.holds(id));
            }
            await(() -> tally.running.get() == 0, () -> "running=" + tally.running);
            assertEquals(0, tally.overlaps.get());
        }

        long succeeded() {
            return futures.stream().filter(f -> !f.isCompletedExceptionally() && f.join().success()).count();
        }
    }

    @Test
    void stopWithMigrationsQueuedAndRunning() throws Exception {
        var random = new Random(12);
        long succeeded = 0, total = 0, failedEvents = 0;
        for (int cycle = 0; cycle < 1_000; cycle++) {
            var c = new Cycle(cycle % 3 == 0 ? 2 + random.nextInt(4) : 0);
            c.migrate(null);
            var goal = random.nextInt(ENTITIES + 1);
            await(() -> c.futures.stream().filter(CompletableFuture::isDone).count() >= goal,
                  () -> "done fewer than " + goal);
            c.migration.stop();
            c.assertStopped();
            succeeded += c.succeeded();
            total += c.futures.size();
            failedEvents += c.tally.failed.get();
        }
        System.out.println("R3|CrossProcessMigration new+stop: cycles=1000 migrations=" + total + " succeeded="
                           + succeeded + " eventsSeenFailing=" + failedEvents);
    }

    /**
     * <b>Known defect, owned by PR 458</b> (branch fix/migration-stop-waits-for-futures): stop() called from a listener
     * of the controller waits for migrations that need the thread it is called on. It holds that thread for the whole
     * of its two second wait and returns with the controller still running, and nothing stops it afterwards. No caller
     * is left unanswered. This asserts that behaviour, so that it goes red when the defect is fixed: update it then.
     */
    @Test
    void knownDefectOfPr458_stopFromAListenerHoldsTheThreadAndLeavesTheControllerRunning() throws Exception {
        for (int cycle = 0; cycle < 10; cycle++) {
            var c = new Cycle(0);
            var called = new AtomicBoolean();
            var took = new long[1];
            var returned = new AtomicBoolean();
            var ended = new AtomicInteger();
            var at = 1 + cycle % 5;
            var running = new AtomicBoolean();  // the controller, as stop() returned
            var unanswered = new AtomicInteger(); // callers, as stop() returned
            c.migrate(new EventListener() {
                @Override
                public void ended(Event event, long time) {
                    if (ended.incrementAndGet() >= at && called.compareAndSet(false, true)) {
                        var start = System.nanoTime();
                        c.migration.stop();
                        took[0] = System.nanoTime() - start;
                        running.set(c.migration.isControllerRunningForTesting());
                        unanswered.set((int) c.futures.stream().filter(f -> !f.isDone()).count());
                        returned.set(true);
                    }
                }
            });
            await(returned::get, () -> "stop() from the listener did not return, ended=" + ended);
            assertEquals(0, unanswered.get(), "a caller was left waiting when stop() returned");
            assertTrue(took[0] >= TimeUnit.MILLISECONDS.toNanos(1_900),
                       "PR 458: stop() no longer holds the listener's thread, " + took[0] / 1_000_000 + " ms");
            assertTrue(running.get(), "PR 458: stop() now returns with the controller stopped");
            await(() -> c.tally.running.get() == 0, () -> "running=" + c.tally.running);
            var watched = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (System.nanoTime() < watched) { // nothing is left that would stop it
                assertTrue(c.migration.isControllerRunningForTesting(), "PR 458: the controller is now stopped later");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
            c.assertStopped();
        }
    }
}
