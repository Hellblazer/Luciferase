package com.hellblazer.luciferase.simulation.animation;

import com.hellblazer.luciferase.simulation.animation.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;

import javax.vecmath.Point3f;
import com.hellblazer.luciferase.simulation.spatial.Cursor;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for VolumeAnimator.
 *
 * @author hal.hildebrand
 */
class VolumeAnimatorIntegrationTest {

    private VolumeAnimator animator;

    @BeforeEach
    void setUp() {
        // Fresh animator per test
    }

    @AfterEach
    void tearDown() {
        // Controllers may hold threads, cleanup if needed
        animator = null;
    }

    @Test
    void testBasicTracking() {
        animator = new VolumeAnimator("test-tracking");

        var cursor = animator.track(new Point3f(1000f, 1000f, 1000f));

        assertEquals(indexed(1000f, 1000f, 1000f), cursor.getLocation(), "Should track entity");
    }

    @Test
    void testMultipleEntities() {
        animator = new VolumeAnimator("test-multiple");

        var cursors = new ArrayList<Cursor>();
        for (int i = 0; i < 10; i++) {
            var x = 1000f + i * 100f;
            cursors.add(animator.track(new Point3f(x, x, x)));
        }

        for (int i = 0; i < 10; i++) {
            var x = 1000f + i * 100f;
            assertEquals(indexed(x, x, x), cursors.get(i).getLocation(), "Should track entity " + i);
        }
    }

    @Test
    void testInvalidPosition() {
        animator = new VolumeAnimator("test-invalid");

        // Negative position (outside valid range [0, WORLD_SCALE])
        var invalid = new Point3f(-100f, -100f, -100f);
        var cursor = animator.track(invalid);

        assertNull(cursor, "Should reject invalid position");
    }

    @Test
    void testEdgePositions() {
        animator = new VolumeAnimator("test-edge");

        // Valid positions span 0 to 32200 (the index holds them divided by that scale)
        var positions = new Point3f[]{
            new Point3f(0f, 0f, 0f),
            new Point3f(32200f, 32200f, 32200f),
            new Point3f(16100f, 16100f, 16100f)
        };

        for (var pos : positions) {
            var cursor = animator.track(pos);
            assertEquals(indexed(pos.x, pos.y, pos.z), cursor.getLocation(), "Should track edge position: " + pos);
        }
        assertNull(animator.track(new Point3f(32201f, 0f, 0f)), "a position past the edge is refused");
    }

    @Test
    @SuppressWarnings("deprecation")
    void testBackwardCompatibilityDeprecatedConstructor() {
        // Test deprecated constructor still works
        var deprecatedAnimator = new VolumeAnimator("test-deprecated", new Object(), new Object());
        animator = deprecatedAnimator;

        var cursor = deprecatedAnimator.track(new Point3f(1000f, 1000f, 1000f));

        assertEquals(indexed(1000f, 1000f, 1000f), cursor.getLocation(), "Deprecated animator should track entities");
    }

    @Test
    @Tag("performance")
    void testPerformanceBaseline() {
        // Measure tracking performance without tumbler (baseline)
        animator = new VolumeAnimator("test-perf-baseline");

        var start = System.nanoTime();
        for (int i = 0; i < 1000; i++) {
            var x = 1000f + i * 10f;
            var y = 1000f + i * 10f;
            var z = 1000f + i * 10f;
            animator.track(new Point3f(x, y, z));
        }
        var duration = System.nanoTime() - start;

        assertTrue(duration > 0, "Should complete tracking");
        double opsPerSec = 1000.0 / (duration / 1_000_000_000.0);
        assertTrue(opsPerSec > 100, "Should have reasonable throughput (>100 ops/sec), was: " + opsPerSec);
    }

    @Test
    void testConcurrentTracking() {
        // Verify thread-safety of concurrent tracking
        animator = new VolumeAnimator("test-concurrent");

        var threads = new Thread[4];
        var cursors = new java.util.concurrent.atomic.AtomicInteger();
        var errors = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        for (int t = 0; t < threads.length; t++) {
            final int threadId = t;
            threads[t] = new Thread(() -> {
                try {
                    for (int i = 0; i < 25; i++) {
                        var x = 1000f + threadId * 1000f + i * 10f;
                        var y = 1000f + threadId * 1000f + i * 10f;
                        var z = 1000f + threadId * 1000f + i * 10f;
                        if (animator.track(new Point3f(x, y, z)) != null) {
                            cursors.incrementAndGet();
                        }
                    }
                } catch (Throwable e) {
                    errors.add(e);
                }
            });
            threads[t].setDaemon(true);
        }

        // Start all threads
        for (var thread : threads) {
            thread.start();
        }

        // Wait for completion
        for (var thread : threads) {
            try {
                thread.join(60_000);
            } catch (InterruptedException e) {
                fail("Thread interrupted: " + e.getMessage());
            }
            assertFalse(thread.isAlive(), "tracking thread must finish");
        }

        assertTrue(errors.isEmpty(), "Concurrent tracking must not throw: " + errors);
        // Every position is inside the world, so each of the 4 x 25 tracks yields a cursor
        assertEquals(100, cursors.get(), "every concurrent track() must return a cursor");
    }

    private static Point3f indexed(float x, float y, float z) {
        return new Point3f(x / 32200f, y / 32200f, z / 32200f);
    }
}
