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
            if (n > 0) {
                logged.add(n);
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
        assertEquals(1, log.record("b"), "b's first refusal is logged though a has been refused 50 times");
        assertEquals(0, log.record("b"));
    }

    @Test
    void theTrackedEntitiesAreBoundedAndTheRestShareATally() {
        var log = new RefusedMoveLog();
        for (int i = 0; i < RefusedMoveLog.MAX_TRACKED; i++) {
            assertEquals(1, log.record("tracked-" + i), "within the cap each entity's first refusal is logged");
        }
        // Past the cap an untracked id counts toward one shared tally: logged every 100th
        long loggedPastCap = 0;
        for (int i = 0; i < 250; i++) {
            if (log.record("late-" + i) > 0) {
                loggedPastCap++;
            }
        }
        assertEquals(2, loggedPastCap, "the shared tally logs refusals 100 and 200 of 250");
        assertEquals(RefusedMoveLog.MAX_TRACKED + 250, log.total());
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
}
