package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for RegionBuilder - records, position conversion, and constructor.
 */
@Timeout(60)
class RegionBuilderTest {

    private RegionBuilder regionBuilder;

    @BeforeEach
    void setUp() {
        regionBuilder = new RegionBuilder(2, 100, 10, 64);
    }

    @AfterEach
    void tearDown() {
        if (regionBuilder != null) {
            regionBuilder.close();
        }
    }

    @Test
    void testBuildESVO_producesNonEmptyResult() {
        // Create sample voxel positions
        var voxels = List.of(
                new Point3i(10, 20, 30),
                new Point3i(15, 25, 35),
                new Point3i(20, 30, 40)
        );

        // Build ESVO octree
        var octreeData = regionBuilder.buildESVO(voxels);

        // Verify non-empty result
        assertNotNull(octreeData, "ESVO octree data should not be null");
        assertTrue(octreeData.getNodeCount() > 0, "ESVO octree should have nodes");

        // Verify nodes were created
        var nodeIndices = octreeData.getNodeIndices();
        assertTrue(nodeIndices.length > 0, "ESVO octree should have node indices");

        // Verify actual nodes exist
        assertTrue(octreeData.getNode(0) != null, "Root node should exist");
    }

    @Test
    void testBuildEmptyRegion_returnsEmptyResult() {
        // Build with empty voxel list
        var emptyVoxels = new ArrayList<Point3i>();
        var octreeData = regionBuilder.buildESVO(emptyVoxels);

        // Verify minimal structure (OctreeBuilder returns minimal structure for empty input)
        assertEquals(0, octreeData.getNodeCount(), "no voxels, no nodes");
    }

    @Test
    void testPositionsToVoxels_normalizesCorrectly() {
        // Create positions in world space
        var positions = List.of(
                new Point3f(0.5f, 0.5f, 0.5f),  // Center of region
                new Point3f(1.0f, 1.0f, 1.0f),  // Max corner
                new Point3f(0.0f, 0.0f, 0.0f)   // Min corner
        );

        var bounds = new RegionBounds(0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f);

        // Convert to voxels
        var voxels = regionBuilder.positionsToVoxels(positions, bounds);

        // Verify correct normalization and quantization
        assertEquals(3, voxels.size());

        // Center (0.5, 0.5, 0.5) → (32, 32, 32) for 64³ grid
        assertEquals(32, voxels.get(0).x);
        assertEquals(32, voxels.get(0).y);
        assertEquals(32, voxels.get(0).z);

        // Max corner (1.0, 1.0, 1.0) → (63, 63, 63) - clamped to gridResolution-1
        assertEquals(63, voxels.get(1).x);
        assertEquals(63, voxels.get(1).y);
        assertEquals(63, voxels.get(1).z);

        // Min corner (0.0, 0.0, 0.0) → (0, 0, 0)
        assertEquals(0, voxels.get(2).x);
        assertEquals(0, voxels.get(2).y);
        assertEquals(0, voxels.get(2).z);
    }

    @Test
    void testPositionsToVoxels_clampsOutOfBounds() {
        // Create positions outside region bounds
        var positions = List.of(
                new Point3f(-0.5f, -0.5f, -0.5f),  // Below min
                new Point3f(1.5f, 1.5f, 1.5f),     // Above max
                new Point3f(0.5f, -1.0f, 2.0f)     // Mixed out of bounds
        );

        var bounds = new RegionBounds(0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f);

        // Convert to voxels
        var voxels = regionBuilder.positionsToVoxels(positions, bounds);

        // Verify all clamped to valid range [0, 63]
        assertEquals(3, voxels.size());

        // All coordinates should be within [0, 63]
        for (var voxel : voxels) {
            assertTrue(voxel.x >= 0 && voxel.x <= 63,
                    "Voxel x should be clamped: " + voxel.x);
            assertTrue(voxel.y >= 0 && voxel.y <= 63,
                    "Voxel y should be clamped: " + voxel.y);
            assertTrue(voxel.z >= 0 && voxel.z <= 63,
                    "Voxel z should be clamped: " + voxel.z);
        }

        // Below min should clamp to 0
        assertEquals(0, voxels.get(0).x);
        assertEquals(0, voxels.get(0).y);
        assertEquals(0, voxels.get(0).z);

        // Above max should clamp to 63
        assertEquals(63, voxels.get(1).x);
        assertEquals(63, voxels.get(1).y);
        assertEquals(63, voxels.get(1).z);

        // Mixed: x=32 (in bounds), y=0 (clamped), z=63 (clamped)
        assertEquals(32, voxels.get(2).x); // (0.5-0)/(1-0) * 64 = 32
        assertEquals(0, voxels.get(2).y);  // Clamped from negative
        assertEquals(63, voxels.get(2).z); // Clamped from > 63
    }

    @Test
    void testBuildESVT_producesNonEmptyResult() {
        // Create sample voxel positions
        var voxels = List.of(
                new Point3i(10, 20, 30),
                new Point3i(15, 25, 35),
                new Point3i(20, 30, 40)
        );

        // Build ESVT tetree
        var esvtData = regionBuilder.buildESVT(voxels);

        // Verify non-empty result
        assertNotNull(esvtData, "ESVT data should not be null");
        assertTrue(esvtData.nodes().length > 0, "ESVT should have nodes");
        assertTrue(esvtData.maxDepth() > 0, "ESVT should have depth");
        assertTrue(esvtData.nodeCount() > 0, "ESVT should have node count");
        // A voxel-built tree has a cube root at node 0 (type 6, Luciferase-r8jrw); the browser client reads the type
        // from node 0 and the header
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, esvtData.rootType(), "rootType 6 on the wire");
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, esvtData.nodes()[0].getTetType(), "node 0 is the cube root");
    }

    // ===== Day 3 Tests: Backpressure, Circuit Breaker, Eviction =====

    @Test
    void testQueueBackpressure_rejectsInvisibleWhenFull() throws Exception {
        // Builds stay queued until runAll(), so the queue is full exactly when five are submitted.
        var held = new HeldExecutor();
        var smallBuilder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held);

        try {
            var positions = new ArrayList<Point3f>();
            var random = new java.util.Random(42);
            for (int i = 0; i < 500; i++) {
                positions.add(new Point3f(random.nextFloat(), random.nextFloat(), random.nextFloat()));
            }
            var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

            // Fill queue with invisible builds
            for (int i = 0; i < 5; i++) {
                var request = new RegionBuilder.BuildRequest(
                        new RegionId(i, 0),
                        positions,
                        bounds,
                        0,
                        false, // invisible
                        RegionBuilder.BuildType.ESVO,
                        System.currentTimeMillis()
                );
                smallBuilder.build(request); // Should succeed
            }

            // Next invisible build should be rejected
            var rejectedRequest = new RegionBuilder.BuildRequest(
                    new RegionId(999L, 0),
                    positions,
                    bounds,
                    0,
                    false, // invisible
                    RegionBuilder.BuildType.ESVO,
                    System.currentTimeMillis()
            );

            assertThrows(RegionBuilder.BuildQueueFullException.class, () -> {
                smallBuilder.build(rejectedRequest);
            }, "Invisible build should be rejected when queue is full");

        } finally {
            held.runAll();
            smallBuilder.close();
        }
    }

    @Test
    void testQueueBackpressure_evictsInvisibleForVisible_OLogN() throws Exception {
        // Builds stay queued until runAll(), so the queue is full exactly when five are submitted.
        var held = new HeldExecutor();
        var smallBuilder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held);

        try {
            var positions = new ArrayList<Point3f>();
            var random = new java.util.Random(42);
            for (int i = 0; i < 500; i++) {
                positions.add(new Point3f(random.nextFloat(), random.nextFloat(), random.nextFloat()));
            }
            var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

            // Fill queue with invisible builds
            for (int i = 0; i < 5; i++) {
                var request = new RegionBuilder.BuildRequest(
                        new RegionId(i, 0),
                        positions,
                        bounds,
                        0,
                        false, // invisible
                        RegionBuilder.BuildType.ESVO,
                        i // timestamp - earlier requests have lower timestamp
                );
                smallBuilder.build(request);
            }

            assertEquals(5, smallBuilder.getQueueDepth(), "Queue should be full");

            // Submit visible build - should evict oldest invisible
            var visibleRequest = new RegionBuilder.BuildRequest(
                    new RegionId(100L, 0),
                    positions,
                    bounds,
                    0,
                    true, // visible
                    RegionBuilder.BuildType.ESVO,
                    System.currentTimeMillis()
            );

            assertDoesNotThrow(() -> smallBuilder.build(visibleRequest),
                    "Visible build should evict invisible build");

            // Queue depth should still be at max (evicted one, added one)
            assertEquals(5, smallBuilder.getQueueDepth(),
                    "Queue depth should remain at max after eviction");

        } finally {
            held.runAll();
            smallBuilder.close();
        }
    }

    @Test
    void testQueueDepthNeverExceedsMax() throws Exception {
        var smallBuilder = new RegionBuilder(4, 10, 10, 64);

        try {
            var positions = List.of(new Point3f(0.5f, 0.5f, 0.5f));
            var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

            // Submit many builds rapidly
            for (int i = 0; i < 20; i++) {
                var request = new RegionBuilder.BuildRequest(
                        new RegionId(i, 0),
                        positions,
                        bounds,
                        0,
                        i % 2 == 0, // Alternate visible/invisible
                        RegionBuilder.BuildType.ESVO,
                        System.currentTimeMillis() + i
                );

                try {
                    smallBuilder.build(request);
                } catch (RegionBuilder.BuildQueueFullException e) {
                    // Expected for some requests
                }

                // Verify queue never exceeds max
                assertTrue(smallBuilder.getQueueDepth() <= 10,
                        "Queue depth should never exceed max: " + smallBuilder.getQueueDepth());
            }

        } finally {
            smallBuilder.close();
        }
    }

    @Test
    void testBuildFailure_circuitBreakerActivates() throws Exception {
        var positions = List.of(new Point3f(0.5f, 0.5f, 0.5f));
        var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);
        var regionId = new RegionId(42L, 0);

        // Note: Circuit breaker activates after 3 failures
        // In real implementation, we'd need to inject a failing builder
        // For now, test the CircuitBreakerState directly

        var breaker = new RegionBuilder.CircuitBreakerState();
        long now = System.currentTimeMillis();

        // Record 3 failures
        breaker.recordFailure(now);
        breaker.recordFailure(now + 1000);
        breaker.recordFailure(now + 2000);

        // Circuit breaker should be open (default 60s timeout, 3 failures)
        assertTrue(breaker.isOpen(now + 3000, 60_000L, 3),
                "Circuit breaker should be open after 3 failures");
        assertEquals(3, breaker.getConsecutiveFailures());

        // After 60 seconds, circuit breaker should close
        assertFalse(breaker.isOpen(now + 63000, 60_000L, 3),
                "Circuit breaker should close after 60s timeout");
    }

    @Test
    void testBuildFailure_circuitBreakerResets() throws Exception {
        var breaker = new RegionBuilder.CircuitBreakerState();
        long now = System.currentTimeMillis();

        // Record 2 failures (not enough to trip)
        breaker.recordFailure(now);
        breaker.recordFailure(now + 1000);

        assertFalse(breaker.isOpen(now + 2000, 60_000L, 3),
                "Circuit breaker should not open with only 2 failures");

        // After success, circuit breaker state is cleared by removing from map
        // (tested in integration test with actual builds)
    }

    @Test
    void testBuildFailure_metricsTracked() throws Exception {
        int initialFailed = regionBuilder.getFailedBuilds();

        // Note: To actually test failed builds, we'd need to inject a failing builder
        // For now, verify metrics accessors work
        assertEquals(0, regionBuilder.getTotalBuilds(), "no build yet");
        assertEquals(0, initialFailed);

        // Submit a successful build
        var positions = List.of(new Point3f(0.5f, 0.5f, 0.5f));
        var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);
        var request = new RegionBuilder.BuildRequest(
                new RegionId(1L, 0),
                positions,
                bounds,
                0,
                false,
                RegionBuilder.BuildType.ESVO,
                System.currentTimeMillis()
        );

        var future = regionBuilder.build(request);
        var result = future.get();

        assertNotNull(result);
        assertEquals(1, regionBuilder.getTotalBuilds(), "Total builds should increment");
        assertEquals(initialFailed, regionBuilder.getFailedBuilds(),
                "Failed builds should not increment on success");
    }

    @Test
    void testBackpressure_evictsLowestPriorityInvisible_OLogN() throws Exception {
        // This test verifies S2: O(log n) eviction using ConcurrentSkipListSet.
        // Builds stay held until runAll(), so the depth is what was submitted and no worker thread
        // drains the queue while the test counts it (Luciferase-1gh0v).
        var held = new HeldExecutor();
        var smallBuilder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held);

        try {
            var positions = List.of(new Point3f(0.25f, 0.25f, 0.25f), new Point3f(0.75f, 0.75f, 0.75f));
            var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

            // Add invisible builds with different timestamps
            var timestamps = new long[]{100, 200, 50, 300, 150};
            var futures = new ArrayList<CompletableFuture<RegionBuilder.BuiltRegion>>();

            for (int i = 0; i < 5; i++) {
                futures.add(smallBuilder.build(new RegionBuilder.BuildRequest(
                        new RegionId(i, 0), positions, bounds, 0,
                        false, // invisible
                        RegionBuilder.BuildType.ESVO,
                        timestamps[i])));
            }

            // Submit visible build - should evict oldest (timestamp 50, region 2)
            smallBuilder.build(new RegionBuilder.BuildRequest(
                    new RegionId(200L, 0), positions, bounds, 0,
                    true, // visible
                    RegionBuilder.BuildType.ESVO,
                    1_000L));

            // The eviction uses ConcurrentSkipListSet.pollFirst() which is O(log n)
            // compared to scanning entire queue which would be O(n)
            assertEquals(5, smallBuilder.getQueueDepth());
            assertTrue(futures.get(2).isCompletedExceptionally(),
                    "The invisible build with the lowest timestamp is the one evicted");
            for (int i : new int[]{0, 1, 3, 4}) {
                assertFalse(futures.get(i).isDone(), "Invisible build " + i + " stays queued");
            }

        } finally {
            held.runAll();
            smallBuilder.close();
        }
    }

    /**
     * Luciferase-8znoq.94: an evicted build left the queue count when it was evicted, and its pool task
     * took it out again when it ran, so each eviction undercounted the queue by one. The task of an
     * evicted build must not count again, must not build, and its future must fail so the caller asks again.
     */
    @Test
    void testEvictedBuild_leavesQueueCountOnce_andNeverRuns() throws Exception {
        var held = new HeldExecutor();
        try (var smallBuilder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held)) {
            var positions = List.of(new Point3f(0.5f, 0.5f, 0.5f));
            var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

            var invisible = new ArrayList<CompletableFuture<RegionBuilder.BuiltRegion>>();
            for (int i = 0; i < 5; i++) {
                invisible.add(smallBuilder.build(new RegionBuilder.BuildRequest(
                        new RegionId(i, 0), positions, bounds, 0, false, RegionBuilder.BuildType.ESVO, i)));
            }
            var visible = smallBuilder.build(new RegionBuilder.BuildRequest(
                    new RegionId(100L, 0), positions, bounds, 0, true, RegionBuilder.BuildType.ESVO, 100));

            assertEquals(5, smallBuilder.getQueueDepth(), "Full queue stays full after an eviction");
            assertEquals(6, held.heldCount(), "Every submission, the evicted one included, is a pool task");

            // The evicted build is the first task: running it must not change the depth.
            assertTrue(held.runOne());
            assertEquals(5, smallBuilder.getQueueDepth(),
                    "The task of an evicted build must not take the queue count down a second time");
            assertEquals(0, smallBuilder.getTotalBuilds(), "An evicted build must not run");
            var failure = assertThrows(ExecutionException.class, () -> invisible.get(0).get());
            assertInstanceOf(RegionBuilder.BuildQueueFullException.class, failure.getCause());

            // Each remaining build takes the count down by exactly one.
            for (int expected = 4; expected >= 0; expected--) {
                assertTrue(held.runOne());
                assertEquals(expected, smallBuilder.getQueueDepth());
            }
            assertEquals(5, smallBuilder.getTotalBuilds());
            assertNotNull(visible.get());
            for (int i = 1; i < 5; i++) {
                assertNotNull(invisible.get(i).get());
            }
        }
    }

    /**
     * Luciferase-8znoq.94: invisible builds with the same timestamp (a backfill schedules many in one
     * millisecond) were collapsed by the eviction set, so all but one were immune to eviction.
     */
    @Test
    void testEviction_invisibleBuildsWithEqualTimestamps_areEachEvictable() throws Exception {
        var held = new HeldExecutor();
        try (var smallBuilder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held)) {
            var positions = List.of(new Point3f(0.5f, 0.5f, 0.5f));
            var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

            var invisible = new ArrayList<CompletableFuture<RegionBuilder.BuiltRegion>>();
            for (int i = 0; i < 5; i++) {
                invisible.add(smallBuilder.build(new RegionBuilder.BuildRequest(
                        new RegionId(i, 0), positions, bounds, 0, false, RegionBuilder.BuildType.ESVO, 7L)));
            }
            for (int v = 0; v < 5; v++) {
                final int id = 100 + v;
                assertDoesNotThrow(() -> smallBuilder.build(new RegionBuilder.BuildRequest(
                        new RegionId(id, 0), positions, bounds, 0, true, RegionBuilder.BuildType.ESVO, 100L)),
                        "Visible build " + v + " evicts an invisible build");
            }
            assertEquals(5, smallBuilder.getQueueDepth());
            assertTrue(invisible.stream().allMatch(CompletableFuture::isCompletedExceptionally),
                    "All five equal-timestamp invisible builds were evictable");
            assertThrows(RegionBuilder.BuildQueueFullException.class,
                    () -> smallBuilder.build(new RegionBuilder.BuildRequest(
                            new RegionId(999L, 0), positions, bounds, 0, true, RegionBuilder.BuildType.ESVO, 101L)),
                    "With only visible builds left a visible build is rejected");
            held.runAll();
            assertEquals(0, smallBuilder.getQueueDepth());
        }
    }

    /**
     * Luciferase-csdn1 (0frcy.39): the backpressure admission (check queueSize, evict-or-reject, offer,
     * increment) must be atomic. Saturate a single-worker builder with a concurrent flood of invisible builds
     * (rejected, never evicted, when full) and assert the queue depth NEVER exceeds maxQueueDepth — a sampler
     * records the running max. Without the synchronized admissionLock, concurrent callers could all observe
     * queueSize<max and all offer, overshooting the cap.
     */
    @Test
    void concurrentBuildSubmission_neverExceedsMaxQueueDepth() throws Exception {
        int maxQueueDepth = 5;
        // Heavy-ish voxel set so each build occupies the single worker long enough to keep the queue saturated
        // during the burst (exercising the cap under real contention).
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i < 400; i++) {
            positions.add(new Point3f((i % 64) / 64f, ((i / 64) % 64) / 64f, ((i / 512) % 64) / 64f));
        }
        var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

        try (var builder = new RegionBuilder(1, maxQueueDepth, 10, 64)) { // single worker → queue saturates
            int threads = 48;
            var barrier = new CyclicBarrier(threads);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            var done = new CountDownLatch(threads);
            var maxObserved = new AtomicInteger(0);
            var stopSampler = new AtomicBoolean(false);
            var accepted = new AtomicInteger(0);
            var unexpected = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();

            var sampler = new Thread(() -> {
                while (!stopSampler.get()) {
                    maxObserved.accumulateAndGet(builder.getQueueDepth(), Math::max);
                }
            });
            sampler.start();

            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.submit(() -> {
                    try {
                        barrier.await();
                        for (int k = 0; k < 8; k++) {
                            var req = new RegionBuilder.BuildRequest(
                                new RegionId(id * 100 + k, 0), positions, bounds, 0,
                                false, // invisible → rejected (not evicting) when full, so it stresses the cap
                                RegionBuilder.BuildType.ESVO, 1000L + id);
                            try {
                                builder.build(req);
                                accepted.incrementAndGet();
                            } catch (RegionBuilder.BuildQueueFullException
                                     | RegionBuilder.CircuitBreakerOpenException ignored) {
                                // expected once the queue saturates
                            }
                        }
                    } catch (Throwable e) {
                        unexpected.add(e);
                    } finally {
                        done.countDown();
                    }
                });
            }

            assertTrue(done.await(60, TimeUnit.SECONDS), "submitters must finish");
            stopSampler.set(true);
            sampler.join(60_000);
            assertFalse(sampler.isAlive(), "thread did not finish");
            pool.shutdownNow();

            assertEquals(List.of(), List.copyOf(unexpected), "only backpressure rejections are expected");
            assertTrue(accepted.get() > 0, "some builds must have been admitted");
            assertTrue(maxObserved.get() <= maxQueueDepth,
                       "queue depth must never exceed maxQueueDepth under concurrent submission (no TOCTOU "
                       + "overflow); observed max " + maxObserved.get() + " > " + maxQueueDepth);
            assertTrue(builder.getQueueDepth() <= maxQueueDepth, "final queue depth must be within the cap");
        }
    }

    @Test
    void keyedBuildsAreCountedInTheMetrics() throws Exception {
        var world = new OctreeSpatialIndexFacade(4, 8);
        world.put(1L, new Point3f(100, 100, 100));
        var key = world.keysContaining(new Point3f(100, 100, 100), 4, 4).iterator().next();

        regionBuilder.buildKeyed(key, world, 1L).get(60, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, regionBuilder.getTotalBuilds());
        assertEquals(0, regionBuilder.getFailedBuilds());

        // a key type the builder has no bounds for
        var unknown = regionBuilder.buildKeyed(new com.hellblazer.luciferase.lucien.pyramid.PyramidKey((byte) 0, 0L, 0L),
                                               world, 1L);
        assertThrows(java.util.concurrent.ExecutionException.class,
                     () -> unknown.get(60, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(2, regionBuilder.getTotalBuilds());
        assertEquals(1, regionBuilder.getFailedBuilds());
    }

    @Test
    void testConcurrentBuilds_noCorruption() throws Exception {
        var positions = List.of(new Point3f(0.5f, 0.5f, 0.5f));
        var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);

        // Submit multiple builds concurrently
        var futures = new ArrayList<java.util.concurrent.CompletableFuture<RegionBuilder.BuiltRegion>>();

        for (int i = 0; i < 10; i++) {
            var request = new RegionBuilder.BuildRequest(
                    new RegionId(i, 0),
                    positions,
                    bounds,
                    0,
                    i % 2 == 0,
                    RegionBuilder.BuildType.ESVO,
                    System.currentTimeMillis() + i
            );

            try {
                futures.add(regionBuilder.build(request));
            } catch (RegionBuilder.BuildQueueFullException e) {
                // Expected if queue fills
            }
        }

        assertFalse(futures.isEmpty(), "at least one build must be accepted");

        // Wait for all builds to complete
        for (var future : futures) {
            var result = future.get();
            assertNotNull(result);
            assertTrue(result.serializedData().length > 0);
        }

        // Verify no corruption in metrics
        assertTrue(regionBuilder.getTotalBuilds() >= futures.size());
    }

    @Test
    void testLargeRegionStress_1000Voxels() throws Exception {
        // Create 1000 voxel positions
        var positions = new ArrayList<Point3f>();
        var random = new java.util.Random(42);
        for (int i = 0; i < 1000; i++) {
            positions.add(new Point3f(
                    random.nextFloat(),
                    random.nextFloat(),
                    random.nextFloat()
            ));
        }

        var bounds = new RegionBounds(0, 0, 0, 1, 1, 1);
        var request = new RegionBuilder.BuildRequest(
                new RegionId(1000L, 0),
                positions,
                bounds,
                0,
                false,
                RegionBuilder.BuildType.ESVO,
                System.currentTimeMillis()
        );

        var future = regionBuilder.build(request);
        var result = future.get();

        assertNotNull(result);
        assertTrue(result.serializedData().length > 0);
        assertTrue(result.buildTimeNs() > 0);

        // Verify compression likely happened for large data
        // (A3: > 200 bytes should be compressed)
        if (result.serializedData().length > 200) {
            assertTrue(result.compressed() || result.serializedData().length < 200,
                    "Large data should be compressed");
        }
    }

    /**
     * The only worker is held in a build, so close() gives up waiting and shuts the pool down hard: the running build
     * is interrupted and the one still queued is failed. Takes the 5 s that close() waits.
     */
    @Test
    void testClose_failsPendingBuilds() throws Exception {
        var smallBuilder = new RegionBuilder(1, 100, 10, 64);
        var started = new CountDownLatch(1);
        smallBuilder.afterClaimHook = () -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();   // until close() interrupts the worker
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted by close", e);
            }
        };
        var running = smallBuilder.build(request(1, true, 1));
        assertTrue(started.await(60, TimeUnit.SECONDS), "the worker takes the first build");
        var pending = smallBuilder.build(request(2, true, 2));

        smallBuilder.close();

        assertTrue(pending.isCompletedExceptionally(), "close() fails the build still queued");
        var failure = assertThrows(ExecutionException.class, () -> pending.get(60, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertThrows(ExecutionException.class, () -> running.get(60, TimeUnit.SECONDS), "the held build fails too");
    }

    // ===== Thread Pool Validation Tests =====

    @Test
    void testConstructor_rejectsInvalidPoolSize() {
        var exception = assertThrows(IllegalArgumentException.class,
                () -> new RegionBuilder(0, 100, 10, 64),
                "Should reject buildPoolSize < 1");
        assertTrue(exception.getMessage().contains("buildPoolSize must be >= 1"));
        assertTrue(exception.getMessage().contains("got: 0"));
    }

    @Test
    void testConstructor_rejectsNegativePoolSize() {
        var exception = assertThrows(IllegalArgumentException.class,
                () -> new RegionBuilder(-5, 100, 10, 64),
                "Should reject negative buildPoolSize");
        assertTrue(exception.getMessage().contains("buildPoolSize must be >= 1"));
        assertTrue(exception.getMessage().contains("got: -5"));
    }

    @Test
    void testConstructor_acceptsMinimumPoolSize() {
        // buildPoolSize=1 should be valid
        try (var builder = new RegionBuilder(1, 100, 10, 64)) {
            assertBuilds(builder);
        }
    }

    @Test
    void testConstructor_acceptsRecommendedPoolSize() {
        // buildPoolSize=4 (within recommended 2-8 range) should be valid
        try (var builder = new RegionBuilder(4, 100, 10, 64)) {
            assertBuilds(builder);
        }
    }

    @Test
    void testConstructor_warnsWhenExceedingAvailableProcessors() {
        // This test validates that very large pool sizes don't throw exception
        // (Warning is logged but construction succeeds)
        int excessivePoolSize = Runtime.getRuntime().availableProcessors() + 10;

        try (var builder = new RegionBuilder(excessivePoolSize, 100, 10, 64)) {
            assertBuilds(builder);
            // Construction should succeed despite warning
        }
    }

    @Test
    void buildKeyedProducesDataForOccupiedCell() throws Exception {
        var facade = new OctreeSpatialIndexFacade(4, 8);
        facade.put(1L, new Point3f(100, 100, 100));
        var keys = facade.keysContaining(new Point3f(100, 100, 100), 4, 4);
        var key = keys.iterator().next();
        try (var builder = new RegionBuilder(2, 10, 8, 64)) {
            var result = builder.buildKeyed(key, facade, 1L).get(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertNotNull(result.serializedData());
            assertTrue(result.serializedData().length > 0);
            assertEquals(key, result.key());
        }
    }

    // ===== Review follow-ups (Luciferase-8znoq.94, 1gh0v): queue leak, closed pool, running build, Error, close =====

    private static RegionBuilder.BuildRequest request(long id, boolean visible, long timestamp) {
        return new RegionBuilder.BuildRequest(new RegionId(id, 0), List.of(new Point3f(0.5f, 0.5f, 0.5f)),
                                              new RegionBounds(0, 0, 0, 1, 1, 1), 0, visible,
                                              RegionBuilder.BuildType.ESVO, timestamp);
    }

    /** A finished build used to stay in the priority queue for good: nothing polled it, and the worker never removed it. */
    @Test
    void testFinishedBuilds_leaveNoTicketBehind() throws Exception {
        var held = new HeldExecutor();
        try (var builder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held)) {
            for (int i = 0; i < 5; i++) {
                builder.build(request(i, false, i));
            }
            var visible = builder.build(request(100, true, 100));   // evicts one invisible build
            assertEquals(5, builder.queuedTicketCount(), "the evicted ticket left the queue, the other five wait");

            held.runAll();

            assertNotNull(visible.get());
            assertEquals(0, builder.getQueueDepth());
            assertEquals(0, builder.queuedTicketCount(), "every finished or evicted build is gone from the queue");
        }
    }

    /** The pool refuses the task (it shut down between the closed check and the submit): the ticket is taken back. */
    @Test
    void testBuildWhenThePoolRefuses_rollsTheTicketBack() {
        var held = new HeldExecutor();
        try (var builder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held)) {
            held.rejectNewTasks();

            var thrown = assertThrows(IllegalStateException.class, () -> builder.build(request(1, false, 1)));

            assertTrue(thrown.getMessage().contains("closed"), thrown.getMessage());
            assertEquals(0, builder.getQueueDepth(), "the count of the refused build is taken back");
            assertEquals(0, builder.queuedTicketCount(), "and so is its ticket");
        }
    }

    /**
     * An eviction must pass over a build a worker has already started: counting it out would count it out again
     * when the worker finishes, and failing its future would fail a build that is running.
     */
    @Test
    void testEviction_skipsABuildThatIsAlreadyRunning() throws Exception {
        var held = new HeldExecutor();
        try (var builder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held)) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            builder.afterClaimHook = () -> {
                started.countDown();
                try {
                    assertTrue(release.await(60, TimeUnit.SECONDS), "timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            var invisible = new ArrayList<CompletableFuture<RegionBuilder.BuiltRegion>>();
            for (int i = 0; i < 5; i++) {
                invisible.add(builder.build(request(i, false, i)));   // build 0 is the first eviction candidate
            }
            var worker = new Thread(held::runOne);   // claims build 0 and blocks inside the hook
            worker.start();
            assertTrue(started.await(60, TimeUnit.SECONDS));
            builder.afterClaimHook = null;

            var visible = builder.build(request(100, true, 100));   // must evict build 1, not the running build 0

            assertFalse(invisible.get(0).isDone(), "the running build was not touched");
            var failure = assertThrows(ExecutionException.class, () -> invisible.get(1).get());
            assertInstanceOf(RegionBuilder.BuildQueueFullException.class, failure.getCause());
            assertEquals(5, builder.getQueueDepth(), "the running build still counts: 5 - 1 evicted + 1 visible");

            release.countDown();
            worker.join(60_000);
            assertFalse(worker.isAlive(), "thread did not finish");
            held.runAll();

            assertNotNull(invisible.get(0).get(), "the running build finished normally");
            assertNotNull(visible.get());
            assertEquals(0, builder.getQueueDepth(), "each of the five admitted builds left the count exactly once");
            assertEquals(0, builder.queuedTicketCount());
        }
    }

    /** An Error in a worker (NoClassDefFoundError, OutOfMemoryError) must still complete the future its callers wait on. */
    @Test
    void testErrorInAWorker_completesTheFuture_andLeavesTheQueueClean() throws Exception {
        var held = new HeldExecutor();
        try (var builder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held)) {
            builder.afterClaimHook = () -> { throw new NoClassDefFoundError("scripted"); };
            var future = builder.build(request(1, true, 1));

            assertTrue(held.runOne());

            assertTrue(future.isCompletedExceptionally(), "the caller's pending mark clears");
            var failure = assertThrows(ExecutionException.class, future::get);
            assertInstanceOf(NoClassDefFoundError.class, failure.getCause());
            assertEquals(0, builder.getQueueDepth());
            assertEquals(0, builder.queuedTicketCount());
        }
    }

    /** close() drops the tasks the pool never ran; the callers waiting on them must be told. */
    @Test
    void testClose_failsTheFuturesOfBuildsThatNeverRan() throws Exception {
        var held = new HeldExecutor();
        var builder = new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held);
        var first = builder.build(request(1, true, 1));
        var second = builder.build(request(2, false, 2));

        assertEquals(2, builder.getQueueDepth());

        builder.close();   // nothing has run: the held tasks are dropped

        assertTrue(first.isCompletedExceptionally());
        assertTrue(second.isCompletedExceptionally());
        var failure = assertThrows(ExecutionException.class, first::get);
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertEquals(0, builder.getQueueDepth());
        assertEquals(0, builder.queuedTicketCount());
        held.runAll();   // a dropped task that runs late finds its ticket claimed and does nothing
        assertEquals(0, builder.getTotalBuilds());
    }

    /** The builder's pool takes a request and completes it. */
    private static void assertBuilds(RegionBuilder builder) {
        var region = new RegionId(1L, 0);
        var request = new RegionBuilder.BuildRequest(region, List.of(new Point3f(0.5f, 0.5f, 0.5f)),
                                                     new RegionBounds(0f, 0f, 0f, 1f, 1f, 1f), 0, true,
                                                     RegionBuilder.BuildType.ESVO, 0L);
        var built = assertDoesNotThrow(() -> builder.build(request).get(60, TimeUnit.SECONDS));
        assertEquals(region, built.regionId());
        assertTrue(built.serializedData().length > 0, "one position must give data");
    }
}
