package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.*;

/** The rule for logging a refused move: each entity's first refusal, then every 100th; the tracked set is bounded. */
@Timeout(60)
class RefusedMoveLogTest {

    @Test
    void anEntityIsLoggedFirstThenEveryHundredth() {
        var log = new RefusedMoveLog();
        var logged = new java.util.ArrayList<Long>();
        for (int i = 0; i < 250; i++) {
            var n = log.record("e");
            if (n != null) {
                logged.add(n.count());
                assertTrue(n.ofEntity());
            }
        }
        assertEquals(java.util.List.of(1L, 100L, 200L), logged);
        assertEquals(250, log.total());
    }

    @Test
    void eachEntityHasItsOwnCount() {
        var log = new RefusedMoveLog();
        for (int i = 0; i < 50; i++) {
            log.record("a");
        }
        assertEquals(1, log.record("b").count(), "b's first refusal is logged though a has been refused 50 times");
        assertNull(log.record("b"));
    }

    @Test
    void theTrackedEntitiesAreBoundedAndTheRestShareATally() {
        var log = new RefusedMoveLog();
        for (int i = 0; i < RefusedMoveLog.MAX_TRACKED; i++) {
            assertEquals(1, log.record("tracked-" + i).count(), "within the cap each entity's first refusal is logged");
        }
        // Past the cap an untracked id counts toward one shared tally: logged every 100th
        long loggedPastCap = 0;
        for (int i = 0; i < 250; i++) {
            var logged = log.record("late-" + i);
            if (logged != null) {
                loggedPastCap++;
                // The report says it is a shared tally, not the entity's own count
                assertFalse(logged.ofEntity());
                assertFalse(logged.describe().contains("of this entity"), logged.describe());
                assertTrue(logged.describe().contains("counted together"), logged.describe());
            }
        }
        assertEquals(2, loggedPastCap, "the shared tally logs refusals 100 and 200 of 250");
        assertEquals(RefusedMoveLog.MAX_TRACKED + 250, log.total());
    }

    /** The cap is exact when many entities are first refused at once: exactly 1000 get their own count. */
    @Test
    void theCapHoldsWhenFirstRefusalsArriveTogether() throws Exception {
        var log = new RefusedMoveLog();
        int threads = 8;
        int perThread = 500;                       // 4000 distinct entities against a cap of 1000
        var start = new java.util.concurrent.CountDownLatch(1);
        var firstRefusalsLogged = new java.util.concurrent.atomic.AtomicInteger();
        var workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int base = t * perThread;
            workers[t] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    var logged = log.record("entity-" + (base + i));
                    if (logged != null && logged.ofEntity() && logged.count() == 1) {
                        firstRefusalsLogged.incrementAndGet();   // only a tracked entity's first refusal returns 1
                    }
                }
            });
            workers[t].start();
        }
        start.countDown();
        for (var worker : workers) {
            worker.join(60_000);
            assertFalse(worker.isAlive(), "thread did not finish");
        }

        assertEquals(threads * perThread, log.total());
        assertEquals(RefusedMoveLog.MAX_TRACKED, log.trackedCount());
        assertEquals(RefusedMoveLog.MAX_TRACKED, firstRefusalsLogged.get());
    }

    /** EntityPhysicsManager applies the same rule: it logged every refusal before. */
    @Test
    void entityPhysicsManagerLogsARefusedMoveFirstAndThenEveryHundredth() {
        var pushLeft = new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity, EnhancedBubble b,
                                            float deltaTime) {
                return new Vector3f(-50f, 0f, 0f);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 50f;
            }
        };
        var ctx = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        var logger = ctx.getLogger(EntityPhysicsManager.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.setContext(ctx);
        appender.start();
        logger.addAppender(appender);
        var bubble = new EnhancedBubble(java.util.UUID.randomUUID(), (byte) 10, 16L);
        try {
            var physics = new EntityPhysicsManager(pushLeft, new WorldBounds(-100f, 300f));
            bubble.addEntity("stuck", new Point3f(5f, 100f, 100f), null);
            physics.getVelocities().put("stuck", new Vector3f());
            for (int i = 0; i < 250; i++) {
                physics.updateBubbleEntities(bubble, 0.5f);
            }
            bubble.addEntity("other", new Point3f(5f, 100f, 100f), null);
            physics.getVelocities().put("other", new Vector3f());
            physics.updateBubbleEntities(bubble, 0.5f);

            assertEquals(252, physics.refusedPositionCount());
            var warnings = appender.list.stream()
                                   .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                                   .map(e -> e.getFormattedMessage())
                                   .filter(m -> m.contains("refused"))
                                   .toList();
            assertEquals(4, warnings.size(), "stuck: refusals 1, 100, 200; other: its first");
            assertTrue(warnings.get(3).contains("Entity other "));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            bubble.close();
        }
    }

    /**
     * A behaviour that removes the entity it is asked about leaves the bubble without it: the manager puts no
     * velocity back for that id.
     */
    @Test
    void noVelocityIsPutForAnIdTheBubbleNoLongerHolds() {
        var bubble = new EnhancedBubble(java.util.UUID.randomUUID(), (byte) 10, 16L);
        try {
            EntityBehavior removing = new EntityBehavior() {
                @Override
                public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                                EnhancedBubble b, float deltaTime) {
                    b.removeEntity(entityId);
                    return new Vector3f(1f, 0f, 0f);
                }

                @Override
                public float getAoiRadius() {
                    return 10f;
                }

                @Override
                public float getMaxSpeed() {
                    return 50f;
                }
            };
            var physics = new EntityPhysicsManager(removing, new WorldBounds(-100f, 300f));
            bubble.addEntity("gone", new Point3f(50f, 100f, 100f), null);
            physics.getVelocities().put("gone", new Vector3f());

            physics.updateBubbleEntities(bubble, 0.5f);

            assertFalse(bubble.hasEntity("gone"));
            assertEquals(new Vector3f(), physics.getVelocities().get("gone"),
                         "the velocity the entity had stays; the new one is not put for an id that is gone");
        } finally {
            bubble.close();
        }
    }
}
