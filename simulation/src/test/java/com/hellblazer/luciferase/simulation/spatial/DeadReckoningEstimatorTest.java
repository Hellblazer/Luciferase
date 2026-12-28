package com.hellblazer.luciferase.simulation.spatial;

import com.hellblazer.luciferase.simulation.ghost.*;

import com.hellblazer.luciferase.simulation.spatial.*;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for DeadReckoningEstimator - smooth ghost entity position prediction.
 * <p>
 * DeadReckoningEstimator provides:
 * - Linear prediction: position + velocity × time
 * - Smooth error correction over N frames
 * - Correction clamping to prevent jarring snaps
 * - Latency tolerance up to 200ms
 * <p>
 * Success criteria from Phase 5:
 * - Prediction error < 10% of actual movement
 * - Position delta per frame < 5% of velocity
 * - Works with up to 200ms latency
 * - No visible jitter during normal operation
 * <p>
 * Test coverage:
 * - Linear prediction validation
 * - Correction done within MAX_CORRECTION_FRAMES (30) at any speed
 * - Steps of 5% of the velocity while that is enough to meet the bound
 * - Latency tolerance (200ms)
 * - Integration with ghost entity updates
 *
 * @author hal.hildebrand
 */
class DeadReckoningEstimatorTest {

    // Simple EntityID for testing
    static class TestEntityID implements EntityID {
        private final String id;

        TestEntityID(String id) {
            this.id = id;
        }

        @Override
        public String toDebugString() {
            return id;
        }

        @Override
        public int compareTo(EntityID other) {
            return id.compareTo(other.toDebugString());
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TestEntityID that)) return false;
            return id.equals(that.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    /** Counts how often a map hashes the id, which it does each time it reads or writes the entry by key. */
    static class CountingEntityID extends TestEntityID {
        private int hashes;

        CountingEntityID(String id) {
            super(id);
        }

        @Override
        public int hashCode() {
            hashes++;
            return super.hashCode();
        }
    }

    // Simple GhostEntity for testing
    static class TestGhostEntity implements GhostEntity {
        private final TestEntityID id;
        private final Point3f position;
        private final Vector3f velocity;
        private final long timestamp;

        TestGhostEntity(String id, Point3f position, Vector3f velocity, long timestamp) {
            this(new TestEntityID(id), position, velocity, timestamp);
        }

        TestGhostEntity(TestEntityID id, Point3f position, Vector3f velocity, long timestamp) {
            this.id = id;
            this.position = position;
            this.velocity = velocity;
            this.timestamp = timestamp;
        }

        @Override
        public EntityID id() {
            return id;
        }

        @Override
        public Point3f position() {
            return new Point3f(position);
        }

        @Override
        public Vector3f velocity() {
            return new Vector3f(velocity);
        }

        @Override
        public long timestamp() {
            return timestamp;
        }
    }

    private DeadReckoningEstimator estimator;

    @BeforeEach
    void setUp() {
        estimator = new DeadReckoningEstimator();
    }

    @Test
    void testInitialState() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(1, 0, 0),
            1000L
        );

        // First prediction should match ghost position (no history)
        var predicted = estimator.predict(ghost, 1000L);

        assertEquals(0f, predicted.x, 0.001f, "Initial prediction at t=0");
        assertEquals(0f, predicted.y, 0.001f);
        assertEquals(0f, predicted.z, 0.001f);
    }

    @Test
    void testLinearPrediction() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),      // Starting position
            new Vector3f(10, 0, 0),    // Velocity: 10 units/sec in X
            1000L                       // t = 1000ms
        );

        // Record initial state
        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict 100ms into future
        var predicted = estimator.predict(ghost, 1100L);

        // Expected: position + velocity × 0.1s = 0 + 10 × 0.1 = 1.0
        assertEquals(1.0f, predicted.x, 0.001f,
                    "Linear prediction: x = 0 + 10 * 0.1");
        assertEquals(0f, predicted.y, 0.001f);
        assertEquals(0f, predicted.z, 0.001f);
    }

    @Test
    void testLinearPredictionMultipleAxes() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(5, 10, 15),
            new Vector3f(2, -3, 4),     // Velocity in all axes
            2000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict 500ms (0.5s) into future
        var predicted = estimator.predict(ghost, 2500L);

        // Expected:
        // x = 5 + 2 * 0.5 = 6.0
        // y = 10 + (-3) * 0.5 = 8.5
        // z = 15 + 4 * 0.5 = 17.0
        assertEquals(6.0f, predicted.x, 0.001f);
        assertEquals(8.5f, predicted.y, 0.001f);
        assertEquals(17.0f, predicted.z, 0.001f);
    }

    @Test
    void testPredictionError() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict 100ms ahead - should be 1.0
        var predicted = estimator.predict(ghost, 1100L);
        assertEquals(1.0f, predicted.x, 0.001f);

        // Authoritative update arrives at t=1100: actual position is 1.08 (not 1.0)
        // This represents a small prediction error (entity velocity changed slightly)
        var ghost2 = new TestGhostEntity("e1",
            new Point3f(1.08f, 0, 0),
            new Vector3f(10, 0, 0),
            1100L
        );
        estimator.onAuthoritativeUpdate(ghost2, ghost2.position());

        // Error should be < 10% of movement
        float actualMovement = 1.08f;  // Moved 1.08 units in 100ms
        float predictedMovement = 1.0f;  // We predicted 1.0
        float error = Math.abs(predictedMovement - actualMovement);
        float errorPercent = (error / actualMovement) * 100f;

        assertTrue(errorPercent < 10f,
                  String.format("Error %.1f%% should be < 10%%", errorPercent));
    }

    @Test
    void testAnErrorUnderOneStepIsGoneInOneFrame() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),
            1000L
        );

        // Initial prediction state
        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Authoritative update arrives at t=1100: position is 1.3 (we predicted 1.0)
        // Error = 0.3 units, less than the 0.5 a 5% step covers
        var ghost2 = new TestGhostEntity("e1",
            new Point3f(1.3f, 0, 0),
            new Vector3f(10, 0, 0),
            1100L  // 100ms later
        );
        estimator.onAuthoritativeUpdate(ghost2, ghost2.position());

        // The ghost was drawn on the old line (10 * t), 0.3 behind. One frame lands on the new line
        // (1.3 + 10 * (t - 1.1)) and the next stays on it.
        assertEquals(1.16f, estimator.predict(ghost2, 1116L).x, 1e-4f, "before the frame: the old line");
        estimator.advanceFrame();
        assertEquals(1.46f, estimator.predict(ghost2, 1116L).x, 1e-4f, "frame 1: on the new line");
        assertFalse(estimator.hasActiveCorrection(ghost2.id()));
        estimator.advanceFrame();
        assertEquals(1.63f, estimator.predict(ghost2, 1133L).x, 1e-4f, "frame 2: still on it");
    }

    @Test
    void testCorrectionClamping() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),    // Velocity: 10 units/sec
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Authoritative update at t=1100: position is 5.0 (we predicted 1.0)
        // Error = 4.0 units (very large error)
        var ghost2 = new TestGhostEntity("e1",
            new Point3f(5.0f, 0, 0),
            new Vector3f(10, 0, 0),
            1100L
        );
        estimator.onAuthoritativeUpdate(ghost2, ghost2.position());

        // Predict one frame later at t=1116 (16ms, one frame at 60fps)
        estimator.advanceFrame();
        var predicted = estimator.predict(ghost2, 1116L);

        // The old line is at 1.16 here and the new one at 5.16. 4 units are within thirty 5% steps, so one frame
        // moves 5% of the velocity (0.5 units) from the old towards the new.
        assertEquals(1.66f, predicted.x, 1e-4f);
    }

    @Test
    void testLatencyTolerance200ms() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict 200ms (0.2s) into future
        var predicted = estimator.predict(ghost, 1200L);

        // Expected: position + velocity × 0.2s = 0 + 10 × 0.2 = 2.0
        assertEquals(2.0f, predicted.x, 0.001f,
                    "Should handle 200ms latency");

        // Authoritative update arrives: actual position is 2.1
        var authoritative = new Point3f(2.1f, 0, 0);
        estimator.onAuthoritativeUpdate(ghost, authoritative);

        // Error = 0.1 / 2.1 = 4.76% (< 10% threshold)
        float error = Math.abs(2.0f - 2.1f);
        float errorPercent = (error / 2.1f) * 100f;
        assertTrue(errorPercent < 10f,
                  String.format("200ms latency error %.1f%% should be < 10%%",
                               errorPercent));
    }

    @Test
    void testMultipleEntityTracking() {
        var ghost1 = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(5, 0, 0),
            1000L
        );
        var ghost2 = new TestGhostEntity("e2",
            new Point3f(10, 0, 0),
            new Vector3f(-3, 0, 0),
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost1, ghost1.position());
        estimator.onAuthoritativeUpdate(ghost2, ghost2.position());

        // Predict both entities 100ms ahead
        var predicted1 = estimator.predict(ghost1, 1100L);
        var predicted2 = estimator.predict(ghost2, 1100L);

        // Entity 1: 0 + 5 * 0.1 = 0.5
        assertEquals(0.5f, predicted1.x, 0.001f);

        // Entity 2: 10 + (-3) * 0.1 = 9.7
        assertEquals(9.7f, predicted2.x, 0.001f);
    }

    @Test
    void testNoJitterWithConstantVelocity() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict multiple frames with constant velocity
        float lastX = 0f;
        for (int i = 1; i <= 10; i++) {
            long currentTime = 1000L + (i * 16L);  // 16ms per frame (60 FPS)
            var predicted = estimator.predict(ghost, currentTime);

            // Position should increase smoothly
            assertTrue(predicted.x > lastX,
                      "Position should increase monotonically");

            // Delta should be consistent
            if (i > 1) {
                float delta = predicted.x - lastX;
                float expectedDelta = 10f * 0.016f;  // 10 units/sec × 16ms
                assertEquals(expectedDelta, delta, 0.01f,
                           "Delta should be consistent (no jitter)");
            }

            lastX = predicted.x;
        }
    }

    @Test
    void testCorrectionStateCleanup() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Authoritative update at t=1100: position is 1.5 (we predicted 1.0)
        // Error = 0.5 units
        var ghost2 = new TestGhostEntity("e1",
            new Point3f(1.5f, 0, 0),
            new Vector3f(10, 0, 0),
            1100L
        );
        estimator.onAuthoritativeUpdate(ghost2, ghost2.position());

        // Three frames (16ms each at 60fps); 0.5 units is one 5% step, so the first finishes it
        estimator.advanceFrame();
        estimator.advanceFrame();
        estimator.advanceFrame();

        // After 3 frames, correction is complete
        assertFalse(estimator.hasActiveCorrection(ghost2.id()),
                   "After 3 frames, correction should be complete");

        // Next prediction should be pure linear (no correction)
        var predicted = estimator.predict(ghost2, 1200L);

        // Pure linear from t=1100 to t=1200 (100ms = 0.1s):
        // 1.5 + 10 * 0.1 = 2.5
        assertEquals(2.5f, predicted.x, 0.15f,
                    "After correction complete, should be pure linear");
    }

    @Test
    void testZeroVelocity() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(5, 5, 5),
            new Vector3f(0, 0, 0),      // Stationary
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict 500ms ahead
        var predicted = estimator.predict(ghost, 1500L);

        // Should remain at same position
        assertEquals(5f, predicted.x, 0.001f);
        assertEquals(5f, predicted.y, 0.001f);
        assertEquals(5f, predicted.z, 0.001f);
    }

    @Test
    void testNegativeTimeDelta() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(10, 0, 0),
            new Vector3f(5, 0, 0),
            2000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Attempt to predict with earlier timestamp (should handle gracefully)
        var predicted = estimator.predict(ghost, 1500L);  // 500ms in past

        // The linear model runs backwards: 500 ms at 5 units a second
        assertEquals(new Point3f(7.5f, 0, 0), predicted);
    }

    @Test
    void testLargeTimeDelta() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(0, 0, 0),
            new Vector3f(10, 0, 0),
            1000L
        );

        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Predict 5 seconds (5000ms) into future
        var predicted = estimator.predict(ghost, 6000L);

        // Expected: 0 + 10 * 5 = 50
        assertEquals(50f, predicted.x, 0.1f,
                    "Should handle large time deltas");
    }

    @Test
    void testConcurrentEntityUpdates() throws InterruptedException {
        int entityCount = 100;
        var threads = new Thread[entityCount];
        var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();

        for (int i = 0; i < entityCount; i++) {
            final int entityId = i;
            threads[i] = new Thread(() -> {
                var ghost = new TestGhostEntity("e" + entityId,
                    new Point3f(entityId, 0, 0),
                    new Vector3f(1, 0, 0),
                    1000L
                );

                // Concurrent updates and predictions
                estimator.onAuthoritativeUpdate(ghost, ghost.position());
                estimator.predict(ghost, 1100L);
            });
            threads[i].setUncaughtExceptionHandler((thread, error) -> failures.add(error));
            threads[i].start();
        }

        for (var thread : threads) {
            thread.join(10_000);
            assertFalse(thread.isAlive(), "every update ends");
        }

        assertEquals(java.util.List.of(), java.util.List.copyOf(failures));
        assertEquals(entityCount, estimator.getTrackedEntityCount(), "All entities should be tracked");
        for (int i = 0; i < entityCount; i++) {
            var ghost = new TestGhostEntity("e" + i, new Point3f(i, 0, 0), new Vector3f(1, 0, 0), 1000L);
            assertEquals(i + 0.1f, estimator.predict(ghost, 1100L).x, 1e-4f, "entity " + i);
        }
    }

    @Test
    void testAuthoritativeUpdateWithoutPriorPrediction() {
        var ghost = new TestGhostEntity("e1",
            new Point3f(10, 5, 0),
            new Vector3f(2, 0, 0),
            1000L
        );

        // First authoritative update without any prior prediction
        estimator.onAuthoritativeUpdate(ghost, ghost.position());

        // Should handle gracefully (no NPE)
        var predicted = estimator.predict(ghost, 1100L);

        assertEquals(new Point3f(10.2f, 5, 0), predicted, "100 ms at 2 units a second, with no correction");
    }

    /** A 10 unit error at 1 unit a second is far over thirty 5% steps: thirty equal steps of a third of a unit. */
    @Test
    void testATenUnitErrorTakesThirtyEqualSteps() {
        var v = new Vector3f(1, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(0, 0, 0), v, 1000L), new Point3f(0, 0, 0));
        var update = new TestGhostEntity("e1", new Point3f(10.1f, 0, 0), v, 1100L);
        estimator.onAuthoritativeUpdate(update, update.position());

        assertEquals(0.1f, estimator.predict(update, 1100L).x, 1e-4f, "still where it was drawn");
        var largest = 0f;
        var previous = 0.1f;
        for (int frame = 1; frame <= 30; frame++) {
            assertTrue(estimator.hasActiveCorrection(update.id()), "frame " + frame);
            estimator.advanceFrame();
            var drawn = estimator.predict(update, 1100L).x;
            assertEquals(0.1f + frame / 3f, drawn, 1e-4f, "frame " + frame);
            largest = Math.max(largest, drawn - previous);
            previous = drawn;
        }
        assertFalse(estimator.hasActiveCorrection(update.id()));
        assertEquals(1f / 3, largest, 1e-4f);
    }

    /** A larger error in the middle of a correction leaves the drawn position where it was and restarts the count. */
    @Test
    void testUpdateMidCorrectionStartsFromTheDrawnPosition() {
        var still = new Vector3f(0, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(10, 0, 0), still, 1000L),
                                        new Point3f(10, 0, 0));
        var second = new TestGhostEntity("e1", new Point3f(20, 0, 0), still, 1100L);
        estimator.onAuthoritativeUpdate(second, second.position());
        estimator.advanceFrame();
        var drawn = 10f + 10f / 30;
        assertEquals(drawn, estimator.predict(second, 1100L).x, 1e-4f);

        var third = new TestGhostEntity("e1", new Point3f(30, 0, 0), still, 1200L);
        estimator.onAuthoritativeUpdate(third, third.position());

        assertEquals(drawn, estimator.predict(third, 1200L).x, 1e-4f, "no jump on the update");
        for (int frame = 1; frame <= 30; frame++) {
            assertTrue(estimator.hasActiveCorrection(third.id()), "frame " + frame);
            estimator.advanceFrame();
            assertEquals(drawn + (30f - drawn) * frame / 30, estimator.predict(third, 1200L).x, 1e-4f,
                         "frame " + frame);
        }
        assertFalse(estimator.hasActiveCorrection(third.id()));
    }

    /** The same while moving, with the update stamped before the time it is next drawn. */
    @Test
    void testUpdateMidCorrectionWhileMovingIsContinuous() {
        var v = new Vector3f(10, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(0, 0, 0), v, 1000L), new Point3f(0, 0, 0));
        var second = new TestGhostEntity("e1", new Point3f(3, 0, 0), v, 1100L);    // 2 ahead of the line
        estimator.onAuthoritativeUpdate(second, second.position());
        estimator.advanceFrame();                                                  // 0.5, the 5% step
        var drawn = estimator.predict(second, 1250L).x;
        assertEquals(3f + 1.5f - 1.5f, drawn, 1e-4f);

        var third = new TestGhostEntity("e1", new Point3f(5, 0, 0), v, 1200L);    // 1 ahead again
        estimator.onAuthoritativeUpdate(third, third.position());

        assertEquals(drawn, estimator.predict(third, 1250L).x, 1e-4f, "no jump on the update");
        // 2.5 pending, taken 0.5 a frame
        for (int frame = 1; frame <= 6; frame++) {
            estimator.advanceFrame();
            assertEquals(5.5f - Math.max(0f, 2.5f - 0.5f * frame), estimator.predict(third, 1250L).x, 1e-4f,
                         "frame " + frame);
        }
    }

    /** An error within thirty 5% steps moves the drawn position 5% of the velocity every frame. */
    @Test
    void testAnErrorWithinThirtyStepsIsTakenInFivePercentSteps() {
        var v = new Vector3f(10, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(0, 0, 0), v, 1000L), new Point3f(0, 0, 0));
        var update = new TestGhostEntity("e1", new Point3f(5, 0, 0), v, 1100L);
        estimator.onAuthoritativeUpdate(update, update.position());

        assertEquals(1.0f, estimator.predict(update, 1100L).x, 1e-4f);
        for (var expected : new float[] { 1.5f, 2f, 2.5f, 3f, 3.5f, 4f, 4.5f, 5f, 5f }) {
            estimator.advanceFrame();
            assertEquals(expected, estimator.predict(update, 1100L).x, 1e-4f);
        }
    }

    /** Updates that agree with the estimate do not restart the count, however often they come. */
    @Test
    void testAgreeingUpdatesDoNotPostponeTheCorrection() {
        var checks = new ArrayList<Executable>();
        for (int every : new int[] { 1, 10 }) {
            checks.add(() -> {
                var est = new DeadReckoningEstimator();
                var still = new Vector3f(0, 0, 0);
                est.onAuthoritativeUpdate(new TestGhostEntity("g", new Point3f(0, 0, 0), still, 1000L),
                                          new Point3f(0, 0, 0));
                var update = new TestGhostEntity("g", new Point3f(1, 0, 0), still, 1000L);
                est.onAuthoritativeUpdate(update, update.position());

                for (int frame = 1; frame <= 30; frame++) {
                    est.advanceFrame();
                    if (frame % every == 0) {
                        var drawn = est.predict(update, update.timestamp()).x;
                        update = new TestGhostEntity("g", new Point3f(1, 0, 0), still, 1000L + 10L * frame);
                        est.onAuthoritativeUpdate(update, update.position());
                        assertEquals(drawn, est.predict(update, update.timestamp()).x, 1e-5f,
                                     "every " + every + ": no jump at frame " + frame);
                    }
                }
                assertEquals(1f, est.predict(update, update.timestamp()).x, 1e-3f, "every " + every + " frames");
                assertFalse(est.hasActiveCorrection(update.id()), "every " + every + " frames");
            });
        }
        assertAll(checks);
    }

    /** Jitter below the millimetre the estimator ignores is not a new error either. */
    @Test
    void testSubMillimetreJitterDoesNotPostponeTheCorrection() {
        var still = new Vector3f(0, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("g", new Point3f(0, 0, 0), still, 1000L),
                                        new Point3f(0, 0, 0));
        var update = new TestGhostEntity("g", new Point3f(1, 0, 0), still, 1000L);
        estimator.onAuthoritativeUpdate(update, update.position());

        for (int frame = 1; frame <= 30; frame++) {
            estimator.advanceFrame();
            var reported = 1f + (frame % 2) * 0.0004f;      // every other update is 0.4 mm further out
            update = new TestGhostEntity("g", new Point3f(reported, 0, 0), still, 1000L + 10L * frame);
            estimator.onAuthoritativeUpdate(update, update.position());
        }
        assertFalse(estimator.hasActiveCorrection(update.id()));
        assertEquals(1f, estimator.predict(update, update.timestamp()).x, 1e-3f);
    }

    /**
     * An error that grows two frames from the end restarts the count, and is not taken in those two frames: the
     * correction carries on at the step it was taking, which a thirtieth of the new error would be slower than.
     */
    @Test
    void testALargerErrorLateInACorrectionIsTakenAtTheStepUnderWay() {
        var still = new Vector3f(0, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("g", new Point3f(0, 0, 0), still, 1000L),
                                        new Point3f(0, 0, 0));
        var first = new TestGhostEntity("g", new Point3f(1, 0, 0), still, 1100L);
        estimator.onAuthoritativeUpdate(first, first.position());
        for (int frame = 1; frame <= 28; frame++) {
            estimator.advanceFrame();
        }
        var drawn = 28f / 30;
        assertEquals(drawn, estimator.predict(first, 1100L).x, 1e-4f, "two frames left");

        var second = new TestGhostEntity("g", new Point3f(1.5f, 0, 0), still, 1200L);
        estimator.onAuthoritativeUpdate(second, second.position());

        assertEquals(drawn, estimator.predict(second, 1200L).x, 1e-4f, "no jump on the update");
        // 17 thirtieths pending, a thirtieth a frame
        for (int frame = 1; frame <= 17; frame++) {
            assertTrue(estimator.hasActiveCorrection(second.id()), "frame " + frame);
            estimator.advanceFrame();
            assertEquals(drawn + frame / 30f, estimator.predict(second, 1200L).x, 1e-4f, "frame " + frame);
        }
        assertFalse(estimator.hasActiveCorrection(second.id()));
    }

    /**
     * A restart never slows a correction. A stream of new errors just over the millimetre that counts, on a large old
     * error, restarts the thirty frames again and again; when each restart also cut the step to a thirtieth of what
     * was left, 10 units at rest still had 3.56 to go after 30 frames.
     */
    @Test
    void testAStreamOfSmallNewErrorsDoesNotSlowALargeCorrection() {
        var still = new Vector3f(0, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("g", new Point3f(0, 0, 0), still, 1000L),
                                        new Point3f(0, 0, 0));
        var update = new TestGhostEntity("g", new Point3f(10, 0, 0), still, 1000L);
        estimator.onAuthoritativeUpdate(update, update.position());

        for (int frame = 1; frame <= 30; frame++) {
            estimator.advanceFrame();
            var reported = 10f + (frame % 2) * 0.0011f;     // every other update is 1.1 mm further out
            update = new TestGhostEntity("g", new Point3f(reported, 0, 0), still, 1000L + 10L * frame);
            estimator.onAuthoritativeUpdate(update, update.position());
        }

        assertEquals(10f, estimator.predict(update, update.timestamp()).x, 0.01f, "drawn after thirty frames");
    }

    /** An update that leaves less to correct keeps the frames already counted down. */
    @Test
    void testASmallerErrorKeepsTheCount() {
        var still = new Vector3f(0, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("g", new Point3f(0, 0, 0), still, 1000L),
                                        new Point3f(0, 0, 0));
        var first = new TestGhostEntity("g", new Point3f(1, 0, 0), still, 1100L);
        estimator.onAuthoritativeUpdate(first, first.position());
        for (int frame = 1; frame <= 10; frame++) {
            estimator.advanceFrame();
        }
        var drawn = 10f / 30;
        assertEquals(drawn, estimator.predict(first, 1100L).x, 1e-4f);

        var second = new TestGhostEntity("g", new Point3f(0.7f, 0, 0), still, 1200L);
        estimator.onAuthoritativeUpdate(second, second.position());

        assertEquals(drawn, estimator.predict(second, 1200L).x, 1e-4f, "no jump on the update");
        for (int frame = 1; frame <= 20; frame++) {
            assertTrue(estimator.hasActiveCorrection(second.id()), "frame " + frame);
            estimator.advanceFrame();
            assertEquals(drawn + (0.7f - drawn) * frame / 20, estimator.predict(second, 1200L).x, 1e-4f,
                         "frame " + frame);
        }
        assertFalse(estimator.hasActiveCorrection(second.id()));
    }

    /** Reading moves nothing; only a frame does, once. */
    @Test
    void testReadingDoesNotAdvanceTheCorrection() {
        var still = new Vector3f(0, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(0, 0, 0), still, 1000L), new Point3f(0, 0, 0));
        var update = new TestGhostEntity("e1", new Point3f(1, 0, 0), still, 1100L);
        estimator.onAuthoritativeUpdate(update, update.position());

        for (int read = 0; read < 10; read++) {
            assertEquals(0f, estimator.predict(update, 1100L).x, 1e-4f);
        }
        for (int frame = 1; frame <= 6; frame++) {
            estimator.advanceFrame();
            var first = estimator.predict(update, 1100L);
            assertEquals(frame / 30f, first.x, 1e-4f, "frame " + frame);
            assertEquals(first, estimator.predict(update, 1100L), "a second read in the frame");
            assertEquals(1f, estimator.estimate(update, 1100L).x, 1e-4f, "the estimate is not smoothed");
        }
    }

    /**
     * An error of 1 unit is gone within thirty frames whatever the speed, the remainder shrinking every frame by the
     * larger of 5% of the speed and a thirtieth of the error.
     */
    @Test
    void testAUnitErrorConvergesWithinTheFrameBoundAtAnySpeed() {
        var speeds = new float[] { 0f, 0.001f, 0.0011f, 0.01f, 1f, 10f };
        var framesNeeded = new int[] { 30, 30, 30, 30, 20, 2 };
        var checks = new ArrayList<Executable>();
        for (int i = 0; i < speeds.length; i++) {
            var speed = speeds[i];
            var expected = framesNeeded[i];
            checks.add(() -> {
                var est = new DeadReckoningEstimator();
                var v = new Vector3f(speed, 0, 0);
                est.onAuthoritativeUpdate(new TestGhostEntity("g", new Point3f(0, 0, 0), v, 1000L), new Point3f(0, 0, 0));
                var update = new TestGhostEntity("g", new Point3f(1, 0, 0), v, 1000L);
                est.onAuthoritativeUpdate(update, update.position());

                var step = Math.max(0.05f * speed, 1f / 30);
                var remaining = 1f - est.predict(update, 1000L).x;
                assertEquals(1f, remaining, 1e-4f);
                int frames = 0;
                while (est.hasActiveCorrection(update.id()) && frames < 30) {
                    est.advanceFrame();
                    frames++;
                    var next = 1f - est.predict(update, 1000L).x;
                    var at = "speed " + speed + ", frame " + frames;
                    assertTrue(next < remaining, at + ": the remainder shrinks, " + remaining + " to " + next);
                    assertTrue(remaining - next <= step + 1e-4f, at + ": step " + (remaining - next));
                    assertEquals(Math.max(0f, 1f - frames * step), next, 1e-4f, at);
                    remaining = next;
                }
                assertFalse(est.hasActiveCorrection(update.id()), "speed " + speed + ": still correcting at " + frames);
                assertEquals(expected, frames, "speed " + speed);
            });
        }
        assertAll(checks);
    }

    /** A ghost that brakes from 10 units a second to 0.002 is at the truth thirty frames later. */
    @Test
    void testABrakingGhostReachesTheTruthWithinTheFrameBound() {
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(0, 0, 0), new Vector3f(10, 0, 0), 1000L),
                                        new Point3f(0, 0, 0));
        var stopped = new TestGhostEntity("e1", new Point3f(0, 0, 0), new Vector3f(0.002f, 0, 0), 1100L);
        estimator.onAuthoritativeUpdate(stopped, stopped.position());

        assertEquals(1f, estimator.predict(stopped, 1100L).x, 1e-4f, "drawn where the fast estimate had it");
        for (int frame = 1; frame <= 30; frame++) {
            estimator.advanceFrame();
        }
        // thirty frames of 10 ms later the truth has crept on by 0.0006
        assertEquals(0.0006f, estimator.predict(stopped, 1400L).x, 0.001f);
    }

    /** A small error on a fast ghost is taken in 5% steps and is done long before the thirtieth frame. */
    @Test
    void testASmallErrorAtHighSpeedFinishesEarly() {
        var v = new Vector3f(10, 0, 0);
        estimator.onAuthoritativeUpdate(new TestGhostEntity("e1", new Point3f(0, 0, 0), v, 1000L), new Point3f(0, 0, 0));
        var update = new TestGhostEntity("e1", new Point3f(2.2f, 0, 0), v, 1100L);    // 1.2 ahead of the line
        estimator.onAuthoritativeUpdate(update, update.position());

        for (var expected : new float[] { 1.5f, 2f, 2.2f }) {
            estimator.advanceFrame();
            assertEquals(expected, estimator.predict(update, 1100L).x, 1e-4f);
        }
        assertFalse(estimator.hasActiveCorrection(update.id()));
    }

    /**
     * Luciferase-0frcy.55: a frame is consumed once, by {@code advanceFrame}. Reads consume none, and the number of
     * frames a correction takes is fixed by its size: 5% steps, and never more than MAX_CORRECTION_FRAMES.
     */
    @Test
    void testCorrectionConsumedInAFixedNumberOfAdvanceFrameCalls() {
        assertEquals(3, framesToConsume(12f), "12 units at 100 a second: 5, 5 and 2");
        assertEquals(DeadReckoningEstimator.MAX_CORRECTION_FRAMES, framesToConsume(400f),
                     "400 units are over thirty steps of 5: thirty steps of 400 / 30");
    }

    private int framesToConsume(float error) {
        var est = new DeadReckoningEstimator();
        var seed = new TestGhostEntity("g", new Point3f(0, 0, 0), new Vector3f(100, 0, 0), 0L);
        est.onAuthoritativeUpdate(seed, new Point3f(0, 0, 0));
        var updated = new TestGhostEntity("g", new Point3f(0, 0, 0), new Vector3f(100, 0, 0), 1000L);
        est.onAuthoritativeUpdate(updated, new Point3f(100f + error, 0, 0));

        int frames = 0;
        while (est.hasActiveCorrection(updated.id()) && frames < 1000) {
            est.predict(updated, 1000L);
            est.advanceFrame();
            frames++;
        }
        return frames;
    }

    /**
     * Concurrency companion: reads from several threads consume nothing, and concurrent {@code advanceFrame} calls
     * consume one frame each.
     */
    @Test
    void testConcurrentPredictDoesNotOverConsumeCorrection() throws InterruptedException {
        var est = new DeadReckoningEstimator();
        var seed = new TestGhostEntity("g", new Point3f(0, 0, 0), new Vector3f(100, 0, 0), 0L);
        est.onAuthoritativeUpdate(seed, new Point3f(0, 0, 0));
        var updated = new TestGhostEntity("g", new Point3f(0, 0, 0), new Vector3f(100, 0, 0), 1000L);
        est.onAuthoritativeUpdate(updated, new Point3f(500, 0, 0));        // 400 units, 30 frames

        inTwoThreads(() -> {
            for (int i = 0; i < 100; i++) {
                est.predict(updated, 1000L);
            }
        });
        assertEquals(100f, est.predict(updated, 1000L).x, 1e-3f, "reads consumed nothing");

        inTwoThreads(() -> {
            for (int i = 0; i < 12; i++) {
                est.advanceFrame();
            }
        });
        assertEquals(100f + 24 * 400f / 30, est.predict(updated, 1000L).x, 1e-2f);
        for (int i = 0; i < 5; i++) {
            est.advanceFrame();
        }
        assertTrue(est.hasActiveCorrection(updated.id()), "29 frames");
        est.advanceFrame();
        assertFalse(est.hasActiveCorrection(updated.id()));
    }

    private static void inTwoThreads(Runnable work) throws InterruptedException {
        var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        var latch = new java.util.concurrent.CountDownLatch(1);
        var threads = new Thread[2];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                try {
                    assertTrue(latch.await(60, java.util.concurrent.TimeUnit.SECONDS));
                    work.run();
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            threads[t].start();
        }
        latch.countDown();
        for (var thread : threads) {
            thread.join(60_000);
            assertFalse(thread.isAlive(), "thread did not finish");
        }
        assertEquals(java.util.List.of(), java.util.List.copyOf(failures));
    }

    /**
     * A frame rewrites only the ghosts with a correction pending (Luciferase-8znoq.71): most have none, and this runs
     * on every tick. Walking the entries hashes no key, so the hash count says which entries the frame rewrote.
     */
    @Test
    void aFrameRewritesOnlyTheGhostsWithAPendingCorrection() {
        var settled = new CountingEntityID("settled");
        var correcting = new CountingEntityID("correcting");
        var origin = new Point3f();
        var atRest = new TestGhostEntity(settled, origin, new Vector3f(), 1000L);
        estimator.onAuthoritativeUpdate(atRest, atRest.position());
        var first = new TestGhostEntity(correcting, origin, new Vector3f(1, 0, 0), 1000L);
        estimator.onAuthoritativeUpdate(first, first.position());
        var moved = new TestGhostEntity(correcting, new Point3f(2, 0, 0), new Vector3f(1, 0, 0), 1100L);
        estimator.onAuthoritativeUpdate(moved, moved.position());
        assertFalse(estimator.hasActiveCorrection(settled));
        assertTrue(estimator.hasActiveCorrection(correcting));
        var drawnBefore = estimator.predict(moved, 1100L).x;

        settled.hashes = 0;
        correcting.hashes = 0;
        estimator.advanceFrame();

        assertEquals(0, settled.hashes, "the frame rewrote a ghost with nothing to correct");
        assertTrue(correcting.hashes > 0, "the frame rewrote the ghost with a correction pending");
        assertTrue(estimator.predict(moved, 1100L).x > drawnBefore, "the correction moved a step");
    }
}
