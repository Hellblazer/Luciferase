package com.hellblazer.luciferase.simulation.animation;

import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.events.EntityUpdateEvent;
import com.hellblazer.luciferase.simulation.ghost.InMemoryGhostChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ghost entity animation integration (Phase 7B.4).
 * <p>
 * Validates that ghost entities are included in the animation loop and their positions
 * are correctly updated via dead reckoning on each animation frame.
 * <p>
 * Test Coverage:
 * - Ghost entities appear in animated entity collection
 * - Ghost positions extrapolated via dead reckoning
 * - Mixed animation of owned entities and ghosts
 * - Ghost removal from animation after culling
 * - Animation frame ticks update ghost positions
 * - 100 ghosts add less than 150% to the cost of an animated frame (performance tag)
 * - Velocity affects ghost position updates
 * - Ghosts don't modify spatial index (read-only)
 * <p>
 * Success Criteria (Phase 7B.4):
 * - ✅ VolumeAnimator includes ghosts in animation
 * - ✅ AnimationFrame ticks ghost positions
 * - ✅ Ghosts can appear in spatial index (optional)
 * - ✅ No breaking changes to animation API
 * - ✅ Integration with RealTimeController tick works
 *
 * @author hal.hildebrand
 */
class VolumeAnimatorGhostTest {

    private static final Logger log = LoggerFactory.getLogger(VolumeAnimatorGhostTest.class);

    private static final int GHOST_WARMUP_PASSES = 20;
    /** Odd, so the median is one of the samples. */
    private static final int GHOST_TIMED_PASSES  = 21;
    private static final int FRAMES_PER_PASS     = 10_000;

    private EnhancedBubble bubble;
    private RealTimeController controller;
    private EnhancedVolumeAnimator animator;
    private UUID remoteBubbleId;

    @BeforeEach
    void setUp() {
        var bubbleId = UUID.randomUUID();
        remoteBubbleId = UUID.randomUUID();

        // Create bubble with RealTimeController and InMemoryGhostChannel
        controller = new RealTimeController(bubbleId, "test-bubble", 100); // 100 Hz tick rate

        bubble = new EnhancedBubble(
            bubbleId,
            (byte) 10, // Spatial level
            16L,       // Target frame ms
            controller
        );

        animator = new EnhancedVolumeAnimator(bubble, controller);
    }

    @AfterEach
    void tearDown() {
        if (controller != null && controller.isRunning()) {
            controller.stop();
        }
    }

    /**
     * Test 1: Ghosts appear in animated entity collection.
     */
    @Test
    void testAnimatorIncludesGhosts() {
        // Add 10 owned entities
        for (int i = 0; i < 10; i++) {
            var entityId = "owned-" + i;
            var position = new Point3f(0.1f + i * 0.05f, 0.1f, 0.1f);
            bubble.addEntity(entityId, position, "owned-content");
        }

        // Add 5 ghost entities via GhostStateManager
        for (int i = 0; i < 5; i++) {
            var ghostId = new StringEntityID("ghost-" + i);
            var position = new Point3f(0.5f + i * 0.05f, 0.5f, 0.5f);
            var velocity = new Point3f(0.0f, 0.0f, 0.0f);

            var event = new EntityUpdateEvent(
                ghostId,
                position,
                velocity,
                controller.getSimulationTime(),
                controller.getLamportClock()
            );

            bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);
        }

        // Get all animated entities (owned + ghosts)
        var animatedEntities = animator.getAnimatedEntities();

        // Verify: 10 owned + 5 ghosts = 15 total
        assertEquals(15, animatedEntities.size(),
            "Should include both owned entities and ghosts");

        // Verify ghost entities are present
        var ghostCount = animatedEntities.stream()
            .filter(e -> e.entityId().toString().startsWith("ghost-"))
            .count();

        assertEquals(5, ghostCount, "Should have 5 ghost entities in animation");
    }

    /**
     * Test 2: Ghost positions are extrapolated via dead reckoning.
     */
    @Test
    void testGhostPositionExtrapolation() {
        // Add a ghost with non-zero velocity
        var ghostId = new StringEntityID("moving-ghost");
        var initialPos = new Point3f(0.5f, 0.5f, 0.5f);
        var velocity = new Point3f(0.1f, 0.0f, 0.0f); // Moving in +X at 0.1 units/sec

        long startTime = controller.getSimulationTime();

        var event = new EntityUpdateEvent(
            ghostId,
            initialPos,
            velocity,
            startTime,
            controller.getLamportClock()
        );

        bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);

        // Simulate 100ms passing (0.1 seconds)
        long futureTime = startTime + 100L;

        // Tick the ghost state manager to update positions
        bubble.tickGhosts(futureTime);

        // Get extrapolated position
        var extrapolatedPos = bubble.getGhostStateManager().getGhostPosition(ghostId, futureTime);

        // Expected: initialPos.x + velocity.x * 0.1s = 0.5 + 0.1 * 0.1 = 0.51
        assertNotNull(extrapolatedPos, "Extrapolated position should exist");
        assertEquals(0.51f, extrapolatedPos.x, 0.01f,
            "Position should be extrapolated based on velocity");
    }

    /**
     * Test 3: Mixed animation of owned entities and ghosts together.
     */
    @Test
    void testOwnedAndGhostsTogether() {
        // Add 50 owned entities
        for (int i = 0; i < 50; i++) {
            var entityId = "owned-" + i;
            var position = new Point3f(0.1f + i * 0.01f, 0.1f, 0.1f);
            bubble.addEntity(entityId, position, "content-" + i);
        }

        // Add 30 ghost entities
        for (int i = 0; i < 30; i++) {
            var ghostId = new StringEntityID("ghost-" + i);
            var position = new Point3f(0.7f + i * 0.01f, 0.7f, 0.7f);
            var velocity = new Point3f(0.0f, 0.0f, 0.0f);

            var event = new EntityUpdateEvent(
                ghostId,
                position,
                velocity,
                controller.getSimulationTime(),
                controller.getLamportClock()
            );

            bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);
        }

        // Tick animator to update all entities
        animator.tick();

        // Verify all entities are animated
        var animatedEntities = animator.getAnimatedEntities();
        assertEquals(80, animatedEntities.size(),
            "Should animate all 80 entities (50 owned + 30 ghosts)");
    }

    /**
     * Test 4: Culled ghosts are removed from animation.
     */
    @Test
    void testGhostRemovalFromAnimation() {
        // Add ghost entity
        var ghostId = new StringEntityID("temp-ghost");
        var position = new Point3f(0.5f, 0.5f, 0.5f);
        var velocity = new Point3f(0.0f, 0.0f, 0.0f);

        var event = new EntityUpdateEvent(
            ghostId,
            position,
            velocity,
            controller.getSimulationTime(),
            controller.getLamportClock()
        );

        bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);

        // Verify ghost is in animation
        var beforeRemoval = animator.getAnimatedEntities();
        assertTrue(beforeRemoval.stream().anyMatch(e -> e.entityId().equals(ghostId)),
            "Ghost should be in animation before removal");

        // Remove ghost
        bubble.getGhostStateManager().removeGhost(ghostId);

        // Verify ghost is no longer in animation
        var afterRemoval = animator.getAnimatedEntities();
        assertFalse(afterRemoval.stream().anyMatch(e -> e.entityId().equals(ghostId)),
            "Ghost should not be in animation after removal");
    }

    /**
     * Test 5: Animation frame ticks update ghost positions.
     */
    @Test
    void testAnimationFrameTicksGhosts() {
        // Add ghost with velocity
        var ghostId = new StringEntityID("animated-ghost");
        var initialPos = new Point3f(0.5f, 0.5f, 0.5f);
        var velocity = new Point3f(0.1f, 0.2f, 0.0f);

        long startTime = controller.getSimulationTime();

        var event = new EntityUpdateEvent(
            ghostId,
            initialPos,
            velocity,
            startTime,
            controller.getLamportClock()
        );

        bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);

        // Tick animator multiple times
        for (int i = 0; i < 10; i++) {
            animator.tick();

            // Simulate time passing (10ms per tick at 100 Hz)
            long currentTime = startTime + (i + 1) * 10L;
            bubble.tickGhosts(currentTime);
        }

        // After 100ms (10 ticks), position should have moved
        var finalPos = bubble.getGhostStateManager().getGhostPosition(
            ghostId,
            startTime + 100L
        );

        assertNotNull(finalPos, "Final position should exist");

        // Expected: initialPos + velocity * 0.1s
        // X: 0.5 + 0.1 * 0.1 = 0.51
        // Y: 0.5 + 0.2 * 0.1 = 0.52
        assertEquals(0.51f, finalPos.x, 0.01f, "X position should update");
        assertEquals(0.52f, finalPos.y, 0.01f, "Y position should update");
    }

    /**
     * Test 6: what 100 ghosts add to an animated frame ({@code animator.tick}, {@code bubble.tickGhosts} and reading the
     * animated positions), against the same frame with none: less than 150% on top.
     * <p>
     * A frame reads the positions because that is what animating them costs. {@code tick} alone reads none (it does
     * every 100th frame, for a log line), so without the read a frame with no ghosts does next to nothing and the ratio
     * of the two is noise.
     * <p>
     * Two bubbles own the same 100 entities and one of them also holds 100 ghosts. They are timed in alternation, after
     * warm-up, and the medians are compared. A ghost lives 500 ms from its timestamp, so the frames' times stay within
     * 300 ms of it, and each pass checks how many entities it animated: a measurement over expired ghosts compares two
     * equal loops.
     */
    @Test
    @Tag("performance")
    void testNoPerformanceRegression() {
        addOwnedEntities(bubble);
        var ghostTime = controller.getSimulationTime();
        for (int i = 0; i < 100; i++) {
            var event = new EntityUpdateEvent(new StringEntityID("ghost-" + i),
                                              new Point3f(0.5f + i * 0.005f, 0.5f, 0.5f),
                                              new Point3f(0.01f, 0.01f, 0.0f), ghostTime,
                                              controller.getLamportClock());
            bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);
        }

        var baselineId = UUID.randomUUID();
        var baselineController = new RealTimeController(baselineId, "baseline-bubble", 100);
        var baseline = new EnhancedBubble(baselineId, (byte) 10, 16L, baselineController);
        addOwnedEntities(baseline);
        var baselineAnimator = new EnhancedVolumeAnimator(baseline, baselineController);

        for (int pass = 0; pass < GHOST_WARMUP_PASSES; pass++) {
            timeFrames(baseline, baselineAnimator, ghostTime, 100);
            timeFrames(bubble, animator, ghostTime, 200);
        }
        var withoutMs = new double[GHOST_TIMED_PASSES];
        var withMs = new double[GHOST_TIMED_PASSES];
        for (int pass = 0; pass < GHOST_TIMED_PASSES; pass++) {
            withoutMs[pass] = timeFrames(baseline, baselineAnimator, ghostTime, 100);
            withMs[pass] = timeFrames(bubble, animator, ghostTime, 200);
        }
        var without = median(withoutMs);
        var with = median(withMs);
        var overhead = (with - without) / without;
        log.info("Ghost overhead {}%: median of {} passes of {} frames, {} ms with no ghosts, {} ms with 100",
                 Math.round(overhead * 100), GHOST_TIMED_PASSES, FRAMES_PER_PASS, without, with);

        assertTrue(overhead < 1.5,
            "Ghost animation overhead should be < 150%, was: " + (overhead * 100) + "% " +
            "(median pass, no ghosts: " + without + "ms, with 100 ghosts: " + with + "ms)");
    }

    private static void addOwnedEntities(EnhancedBubble target) {
        for (int i = 0; i < 100; i++) {
            target.addEntity("owned-" + i, new Point3f(0.1f + i * 0.005f, 0.1f, 0.1f), "content");
        }
    }

    /** Times a pass of frames, then checks that every frame animated {@code entities} entities. */
    private static double timeFrames(EnhancedBubble target, EnhancedVolumeAnimator frames, long ghostTime,
                                     int entities) {
        var animated = 0L;
        var start = System.nanoTime();
        for (int i = 0; i < FRAMES_PER_PASS; i++) {
            frames.tick();
            target.tickGhosts(ghostTime + (i % 30) * 10L);
            animated += frames.getAnimatedEntities().size();
        }
        var elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
        assertEquals((long) entities * FRAMES_PER_PASS, animated, "entities animated in the pass");
        return elapsedMs;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /**
     * Test 7: Velocity affects ghost position on each tick.
     */
    @Test
    void testGhostVelocityInAnimation() {
        // Add two ghosts with different velocities
        var ghost1 = new StringEntityID("fast-ghost");
        var ghost2 = new StringEntityID("slow-ghost");

        var startPos = new Point3f(0.5f, 0.5f, 0.5f);
        var fastVelocity = new Point3f(1.0f, 0.0f, 0.0f);  // Fast
        var slowVelocity = new Point3f(0.1f, 0.0f, 0.0f);  // Slow

        long startTime = controller.getSimulationTime();

        var event1 = new EntityUpdateEvent(ghost1, startPos, fastVelocity, startTime, 1L);
        var event2 = new EntityUpdateEvent(ghost2, startPos, slowVelocity, startTime, 2L);

        bubble.getGhostStateManager().updateGhost(remoteBubbleId, event1);
        bubble.getGhostStateManager().updateGhost(UUID.randomUUID(), event2);

        // Tick for 100ms
        long futureTime = startTime + 100L;
        bubble.tickGhosts(futureTime);

        // Get positions
        var fastPos = bubble.getGhostStateManager().getGhostPosition(ghost1, futureTime);
        var slowPos = bubble.getGhostStateManager().getGhostPosition(ghost2, futureTime);

        // Fast ghost should have moved more
        assertTrue(fastPos.x > slowPos.x,
            "Fast ghost should move further than slow ghost");

        // Verify actual distances
        float fastDistance = fastPos.x - startPos.x;
        float slowDistance = slowPos.x - startPos.x;

        assertEquals(0.1f, fastDistance, 0.01f, "Fast ghost distance");
        assertEquals(0.01f, slowDistance, 0.001f, "Slow ghost distance");
    }

    /**
     * Test: getAnimatedEntities is resilient to concurrent ghost eviction.
     * <p>
     * Documents that the method is a best-effort non-atomic view (Luciferase-7wzml.193):
     * a ghost removed between the membership snapshot and the per-ghost position lookup
     * results in a skipped entry (null guard), never an NPE or incorrect data.
     */
    @Test
    void testGetAnimatedEntitiesHandlesGhostEviction() {
        var ghostId = new StringEntityID("evicted-ghost");
        var position = new Point3f(0.5f, 0.5f, 0.5f);
        var velocity = new Point3f(0.0f, 0.0f, 0.0f);

        var event = new EntityUpdateEvent(
            ghostId,
            position,
            velocity,
            controller.getSimulationTime(),
            controller.getLamportClock()
        );
        bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);

        // Remove the ghost immediately — simulates eviction between snapshot and position lookup
        bubble.getGhostStateManager().removeGhost(ghostId);

        // Must not throw; evicted ghost should simply be absent from result
        assertDoesNotThrow(() -> {
            var entities = animator.getAnimatedEntities();
            assertFalse(entities.stream().anyMatch(e -> e.entityId().equals(ghostId)),
                "Evicted ghost must not appear in animated entities");
        }, "getAnimatedEntities must not NPE on concurrent ghost eviction");
    }

    /**
     * Test 8: Ghosts don't modify spatial index (read-only).
     */
    @Test
    void testSpatialIndexReadOnly() {
        // Add 10 owned entities
        for (int i = 0; i < 10; i++) {
            var entityId = "owned-" + i;
            var position = new Point3f(0.1f + i * 0.05f, 0.1f, 0.1f);
            bubble.addEntity(entityId, position, "content");
        }

        int ownedCount = bubble.entityCount();

        // Add 5 ghosts
        for (int i = 0; i < 5; i++) {
            var ghostId = new StringEntityID("ghost-" + i);
            var position = new Point3f(0.5f + i * 0.05f, 0.5f, 0.5f);
            var velocity = new Point3f(0.0f, 0.0f, 0.0f);

            var event = new EntityUpdateEvent(
                ghostId,
                position,
                velocity,
                controller.getSimulationTime(),
                controller.getLamportClock()
            );

            bubble.getGhostStateManager().updateGhost(remoteBubbleId, event);
        }

        // Tick animator
        animator.tick();

        // Verify spatial index still has only owned entities
        assertEquals(ownedCount, bubble.entityCount(),
            "Spatial index should only contain owned entities (ghosts are read-only)");

        // Verify animator sees both
        var animatedEntities = animator.getAnimatedEntities();
        assertEquals(15, animatedEntities.size(),
            "Animator should see both owned and ghosts");
    }
}
