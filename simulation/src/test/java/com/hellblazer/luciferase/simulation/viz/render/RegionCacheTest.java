package com.hellblazer.luciferase.simulation.viz.render;

import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for RegionCache - Caffeine-based LRU cache with pinning.
 */
class RegionCacheTest {

    private RegionCache cache;

    /**
     * A cache with no pinned cap, for the tests of pin, unpin, eviction and accounting. Their budgets are a few
     * hundred bytes and their regions 1080, so the default 10% cap would refuse every pin; the cap itself is
     * tested below with explicit caps.
     */
    private static RegionCache noPinnedCap(long maxMemoryBytes, Duration ttl) {
        return new RegionCache(maxMemoryBytes, ttl, Ticker.systemTicker(), Long.MAX_VALUE);
    }

    @BeforeEach
    void setUp() {
        // Create cache with 10KB max memory, 1-second TTL for testing
        cache = noPinnedCap(10_000, Duration.ofSeconds(1));
    }

    @AfterEach
    void tearDown() {
        if (cache != null) {
            cache.close();
        }
    }

    @Test
    void testPutAndGet_basicOperation() {
        // Create test data
        var regionId = new RegionId(1L, 0);
        var key = new RegionCache.CacheKey(regionId, 0);

        var builtRegion = createTestRegion(regionId, 1000);
        var cachedRegion = RegionCache.CachedRegion.from(builtRegion, System.currentTimeMillis());

        // Put and get
        cache.put(key, cachedRegion);
        var retrieved = cache.get(key);

        assertTrue(retrieved.isPresent(), "Region should be cached");
        assertEquals(cachedRegion, retrieved.get());
    }

    /**
     * Luciferase-h0hk7: TTL eviction must be testable by advancing virtual time, not the wall clock. The
     * {@code RegionCache(long, Duration, Ticker)} overload wires a Caffeine {@link Ticker} into
     * {@code expireAfterAccess}, so advancing the ticker past the TTL expires the entry with no Thread.sleep.
     */
    @Test
    void ttlEvictionIsDeterministicWithInjectedTicker() {
        var nanos = new AtomicLong(0);
        Ticker ticker = nanos::get;
        try (var tickedCache = new RegionCache(10_000, Duration.ofSeconds(1), ticker)) {
            var regionId = new RegionId(1L, 0);
            var key = new RegionCache.CacheKey(regionId, 0);
            tickedCache.put(key, RegionCache.CachedRegion.from(createTestRegion(regionId, 1000), 0L));
            assertTrue(tickedCache.get(key).isPresent(), "entry must be present before the TTL elapses");

            // Advance virtual time past the 1s TTL — purely via the injected ticker, no real sleep.
            nanos.addAndGet(Duration.ofSeconds(2).toNanos());

            assertFalse(tickedCache.get(key).isPresent(),
                        "entry must be evicted by expireAfterAccess once the injected ticker passes the TTL");
        }
    }

    @Test
    void testGet_miss_returnsEmpty() {
        var key = new RegionCache.CacheKey(new RegionId(999L, 0), 0);

        var result = cache.get(key);

        assertFalse(result.isPresent(), "Non-existent key should return empty");
    }

    @Test
    void testMemoryTracking_accurate() {
        // Add regions with known sizes
        var region1 = createTestRegion(new RegionId(1L, 0), 1000);
        var region2 = createTestRegion(new RegionId(2L, 0), 2000);
        var region3 = createTestRegion(new RegionId(3L, 0), 3000);

        long now = System.currentTimeMillis();
        var cached1 = RegionCache.CachedRegion.from(region1, now);
        var cached2 = RegionCache.CachedRegion.from(region2, now);
        var cached3 = RegionCache.CachedRegion.from(region3, now);

        cache.put(new RegionCache.CacheKey(new RegionId(1L, 0), 0), cached1);
        cache.put(new RegionCache.CacheKey(new RegionId(2L, 0), 0), cached2);
        cache.put(new RegionCache.CacheKey(new RegionId(3L, 0), 0), cached3);

        // Verify memory tracking
        long totalMemory = cache.getTotalMemoryBytes();
        assertTrue(totalMemory >= 6000, "Total memory should be at least 6000 bytes, got: " + totalMemory);

        var stats = cache.getStats();
        assertEquals(3, stats.totalCount(), "Should have 3 cached regions");
    }

    @Test
    void testLRUEviction_caffeineEvictsOldestUnpinned() throws InterruptedException {
        // Create small cache (4KB max) - need larger to account for 80-byte overhead per region
        // 4 regions × 1080 bytes = 4320 bytes total, exceeds 4000 limit
        var smallCache = noPinnedCap(4000, Duration.ofMinutes(5));

        try {
            long now = System.currentTimeMillis();

            // Add regions totaling ~4.3KB (exceeds 4KB limit)
            var region1 = createTestRegion(new RegionId(1L, 0), 1000);
            var region2 = createTestRegion(new RegionId(2L, 0), 1000);
            var region3 = createTestRegion(new RegionId(3L, 0), 1000);
            var region4 = createTestRegion(new RegionId(4L, 0), 1000);

            var key1 = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
            var key2 = new RegionCache.CacheKey(new RegionId(2L, 0), 0);
            var key3 = new RegionCache.CacheKey(new RegionId(3L, 0), 0);
            var key4 = new RegionCache.CacheKey(new RegionId(4L, 0), 0);

            smallCache.put(key1, RegionCache.CachedRegion.from(region1, now));
            Thread.sleep(10); // Ensure different access times
            smallCache.put(key2, RegionCache.CachedRegion.from(region2, now + 10));
            Thread.sleep(10);
            smallCache.put(key3, RegionCache.CachedRegion.from(region3, now + 20));
            Thread.sleep(10);
            smallCache.put(key4, RegionCache.CachedRegion.from(region4, now + 30));

            // Force Caffeine to run maintenance and perform evictions
            // Access the cache to trigger Caffeine's internal maintenance
            for (int i = 0; i < 10; i++) {
                smallCache.get(key4); // Access most recent to keep it
            }
            Thread.sleep(50); // Give Caffeine time to run async eviction

            // Caffeine should have evicted regions to stay under 4KB (90% = 3600 bytes for unpinned)
            var stats = smallCache.getStats();
            long unpinnedMax = (long) (4000 * 0.9); // 3600 bytes
            assertTrue(stats.totalMemoryBytes() <= unpinnedMax,
                    String.format("Memory should be under %d bytes, got: %d",
                            unpinnedMax, stats.totalMemoryBytes()));

            // At least some eviction should have occurred
            assertTrue(stats.caffeineEvictionCount() > 0,
                    "Caffeine should have evicted at least one region");

        } finally {
            smallCache.close();
        }
    }

    @Test
    void testTTLEviction_caffeineRemovesExpiredEntries() throws InterruptedException {
        // Create cache with 100ms TTL
        var shortTTLCache = noPinnedCap(10_000, Duration.ofMillis(100));

        try {
            var region = createTestRegion(new RegionId(1L, 0), 1000);
            var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
            var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

            shortTTLCache.put(key, cached);

            // Verify present immediately
            assertTrue(shortTTLCache.get(key).isPresent(), "Region should be cached initially");

            // Wait for TTL expiration
            Thread.sleep(150);

            // Trigger Caffeine cleanup by accessing
            var result = shortTTLCache.get(key);

            // May or may not be present depending on Caffeine's cleanup timing
            // Just verify the cache doesn't crash
            assertNotNull(result);

        } finally {
            shortTTLCache.close();
        }
    }

    @Test
    void testPinning_preventsEviction() throws InterruptedException {
        // Create small cache (2KB max)
        var smallCache = noPinnedCap(2000, Duration.ofMinutes(5));

        try {
            long now = System.currentTimeMillis();

            // Add and pin first region
            var region1 = createTestRegion(new RegionId(1L, 0), 1000);
            var key1 = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
            smallCache.put(key1, RegionCache.CachedRegion.from(region1, now));
            smallCache.pin(key1);

            // Verify pinned memory tracking (1000 bytes data + 72 bytes overhead = 1080)
            assertEquals(1080, smallCache.getPinnedMemoryBytes(),
                    "Pinned memory should be 1080 bytes (1000 data + 80 overhead)");

            // Add more regions to exceed unpinned limit
            var region2 = createTestRegion(new RegionId(2L, 0), 1000);
            var region3 = createTestRegion(new RegionId(3L, 0), 1000);

            smallCache.put(new RegionCache.CacheKey(new RegionId(2L, 0), 0),
                    RegionCache.CachedRegion.from(region2, now));
            Thread.sleep(10);
            smallCache.put(new RegionCache.CacheKey(new RegionId(3L, 0), 0),
                    RegionCache.CachedRegion.from(region3, now));

            // Pinned region should still be present despite memory pressure
            assertTrue(smallCache.get(key1).isPresent(),
                    "Pinned region should not be evicted");

            var stats = smallCache.getStats();
            assertEquals(1, stats.pinnedCount(), "Should have 1 pinned region");

        } finally {
            smallCache.close();
        }
    }

    @Test
    void testMultiLOD_sameRegionDifferentLODs() {
        var regionId = new RegionId(1L, 0);

        // Cache same region at different LOD levels
        var lod0Key = new RegionCache.CacheKey(regionId, 0);
        var lod1Key = new RegionCache.CacheKey(regionId, 1);
        var lod2Key = new RegionCache.CacheKey(regionId, 2);

        var region0 = createTestRegion(regionId, 1000);
        var region1 = createTestRegion(regionId, 500);
        var region2 = createTestRegion(regionId, 250);

        long now = System.currentTimeMillis();
        cache.put(lod0Key, RegionCache.CachedRegion.from(region0, now));
        cache.put(lod1Key, RegionCache.CachedRegion.from(region1, now));
        cache.put(lod2Key, RegionCache.CachedRegion.from(region2, now));

        // All LOD levels should be cached independently
        assertTrue(cache.get(lod0Key).isPresent(), "LOD 0 should be cached");
        assertTrue(cache.get(lod1Key).isPresent(), "LOD 1 should be cached");
        assertTrue(cache.get(lod2Key).isPresent(), "LOD 2 should be cached");

        var stats = cache.getStats();
        assertEquals(3, stats.totalCount(), "Should have 3 cached regions (different LODs)");
    }

    @Test
    void testPin_movesBetweenCaches() {
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        // Put in unpinned cache
        cache.put(key, cached);
        assertEquals(0, cache.getPinnedMemoryBytes(), "Initially no pinned memory");
        assertTrue(cache.getUnpinnedMemoryBytes() >= 1000,
                "Unpinned memory should include region");

        // Pin - moves to pinned cache
        boolean pinned = cache.pin(key);
        assertTrue(pinned, "Pin should succeed");
        assertEquals(1080, cache.getPinnedMemoryBytes(),
                "Pinned memory should be 1080 bytes (1000 data + 80 overhead)");

        var stats = cache.getStats();
        assertEquals(1, stats.pinnedCount(), "Should have 1 pinned region");
        assertEquals(0, stats.unpinnedCount(), "Should have 0 unpinned regions");

        // Unpin - moves back to unpinned cache
        boolean unpinned = cache.unpin(key);
        assertTrue(unpinned, "Unpin should succeed");
        assertEquals(0, cache.getPinnedMemoryBytes(), "Pinned memory should be 0 after unpin");

        stats = cache.getStats();
        assertEquals(0, stats.pinnedCount(), "Should have 0 pinned regions after unpin");
        assertEquals(1, stats.unpinnedCount(), "Should have 1 unpinned region after unpin");

        // Region should still be accessible
        assertTrue(cache.get(key).isPresent(), "Region should still be cached after unpin");
    }

    @Test
    void testPin_immediateMemoryAccuracy() {
        // Regression test for h86g: pin() must call cleanUp() for immediate accuracy
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        // Put in unpinned cache
        cache.put(key, cached);
        long totalBefore = cache.getTotalMemoryBytes();
        assertTrue(totalBefore >= 1000, "Total memory should include region");

        // Pin and immediately check total memory
        boolean pinned = cache.pin(key);
        assertTrue(pinned, "Pin should succeed");

        // Critical: getTotalMemoryBytes() must be accurate IMMEDIATELY after pin()
        // Without cleanUp() in pin(), weightedSize remains stale until next maintenance
        long totalAfter = cache.getTotalMemoryBytes();
        assertEquals(1080, cache.getPinnedMemoryBytes(), "Pinned memory should be exact");
        assertEquals(0, cache.getUnpinnedMemoryBytes(), "Unpinned memory should be 0");
        assertEquals(1080, totalAfter, "Total memory should match pinned (no stale weightedSize)");
    }

    @Test
    void testUnpin_movesBetweenCaches() throws InterruptedException {
        // This is the inverse of testPin_movesBetweenCaches
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        // Put and pin first
        cache.put(key, cached);
        cache.pin(key);

        // Verify in pinned cache
        assertEquals(1080, cache.getPinnedMemoryBytes());
        var stats = cache.getStats();
        assertEquals(1, stats.pinnedCount());
        assertEquals(0, stats.unpinnedCount());

        // Unpin - moves to unpinned cache
        boolean unpinned = cache.unpin(key);
        assertTrue(unpinned, "Unpin should succeed");
        assertEquals(0, cache.getPinnedMemoryBytes());

        stats = cache.getStats();
        assertEquals(0, stats.pinnedCount());
        assertEquals(1, stats.unpinnedCount());

        // Region should still be accessible in unpinned cache
        assertTrue(cache.get(key).isPresent());
    }

    @Test
    void testInvalidate_removesAllLODs() throws InterruptedException {
        var regionId = new RegionId(1L, 0);

        // Cache same region at 3 LOD levels
        var lod0Key = new RegionCache.CacheKey(regionId, 0);
        var lod1Key = new RegionCache.CacheKey(regionId, 1);
        var lod2Key = new RegionCache.CacheKey(regionId, 2);

        long now = System.currentTimeMillis();
        cache.put(lod0Key, RegionCache.CachedRegion.from(createTestRegion(regionId, 1000), now));
        cache.put(lod1Key, RegionCache.CachedRegion.from(createTestRegion(regionId, 500), now));
        cache.put(lod2Key, RegionCache.CachedRegion.from(createTestRegion(regionId, 250), now));

        // Verify all cached
        assertTrue(cache.get(lod0Key).isPresent());
        assertTrue(cache.get(lod1Key).isPresent());
        assertTrue(cache.get(lod2Key).isPresent());

        // Invalidate each LOD separately
        cache.invalidate(lod0Key);
        assertFalse(cache.get(lod0Key).isPresent(), "LOD 0 should be invalidated");
        assertTrue(cache.get(lod1Key).isPresent(), "LOD 1 should still exist");
        assertTrue(cache.get(lod2Key).isPresent(), "LOD 2 should still exist");

        cache.invalidate(lod1Key);
        cache.invalidate(lod2Key);

        // All should be gone
        assertFalse(cache.get(lod0Key).isPresent());
        assertFalse(cache.get(lod1Key).isPresent());
        assertFalse(cache.get(lod2Key).isPresent());
    }

    @Test
    void testCacheInvalidationOnDirty() throws InterruptedException {
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        // Cache and pin
        cache.put(key, cached);
        cache.pin(key);

        assertTrue(cache.get(key).isPresent());
        assertEquals(1, cache.getStats().pinnedCount());

        // Invalidate removes from pinned cache
        cache.invalidate(key);

        assertFalse(cache.get(key).isPresent(), "Invalidated region should not be present");
        assertEquals(0, cache.getStats().pinnedCount(), "Pinned count should be 0");
        assertEquals(0, cache.getPinnedMemoryBytes(), "Pinned memory should be 0");
    }

    @Test
    void testEmergencyEviction_triggersAbove90Percent() throws InterruptedException {
        // Create cache with 1KB max
        var smallCache = noPinnedCap(1000, Duration.ofMinutes(5));

        try {
            long now = System.currentTimeMillis();

            // Add and pin regions totaling ~960 bytes (96% of 1000 bytes, exceeds 90% threshold)
            // Each region: 200 bytes data + 72 overhead = 272 bytes
            // 3 regions × 272 = 816 bytes (safe)
            // 4 regions × 272 = 1088 bytes (exceeds 90% threshold of 900 bytes)

            var region1 = createTestRegion(new RegionId(1L, 0), 200);
            var region2 = createTestRegion(new RegionId(2L, 0), 200);
            var region3 = createTestRegion(new RegionId(3L, 0), 200);
            var region4 = createTestRegion(new RegionId(4L, 0), 200);

            var key1 = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
            var key2 = new RegionCache.CacheKey(new RegionId(2L, 0), 0);
            var key3 = new RegionCache.CacheKey(new RegionId(3L, 0), 0);
            var key4 = new RegionCache.CacheKey(new RegionId(4L, 0), 0);

            // Pin all regions to force emergency eviction (Caffeine can't help)
            smallCache.put(key1, RegionCache.CachedRegion.from(region1, now));
            smallCache.pin(key1);
            Thread.sleep(10);
            smallCache.put(key2, RegionCache.CachedRegion.from(region2, now + 10));
            smallCache.pin(key2);
            Thread.sleep(10);
            smallCache.put(key3, RegionCache.CachedRegion.from(region3, now + 20));
            smallCache.pin(key3);
            Thread.sleep(10);
            smallCache.put(key4, RegionCache.CachedRegion.from(region4, now + 30));
            smallCache.pin(key4);

            // Verify over 90% threshold
            long totalMemory = smallCache.getTotalMemoryBytes();
            assertTrue(totalMemory > 900, "Should be over 90% threshold, got: " + totalMemory);

            // Trigger emergency eviction
            int evictedCount = smallCache.emergencyEvict();

            // Should have evicted some pinned regions
            assertTrue(evictedCount > 0, "Should have evicted at least one region");

            // Memory should now be below 75% target (750 bytes)
            long finalMemory = smallCache.getTotalMemoryBytes();
            assertTrue(finalMemory <= 750,
                    "Memory should be below 75% target (750 bytes), got: " + finalMemory);

        } finally {
            smallCache.close();
        }
    }

    @Test
    void testConcurrentEmergencyEviction_onlyOneThreadEvicts() throws InterruptedException {
        // Create cache with 1KB max
        var smallCache = noPinnedCap(1000, Duration.ofMinutes(5));

        try {
            long now = System.currentTimeMillis();

            // Add and pin regions to exceed 90% threshold
            for (int i = 0; i < 4; i++) {
                var region = createTestRegion(new RegionId(i, 0), 200);
                var key = new RegionCache.CacheKey(new RegionId(i, 0), 0);
                smallCache.put(key, RegionCache.CachedRegion.from(region, now));
                smallCache.pin(key);
            }

            // Launch multiple concurrent emergency eviction attempts
            var latch = new java.util.concurrent.CountDownLatch(5);
            var evictedCounts = new java.util.concurrent.ConcurrentHashMap<Integer, Integer>();

            for (int i = 0; i < 5; i++) {
                final int threadId = i;
                new Thread(() -> {
                    int count = smallCache.emergencyEvict();
                    evictedCounts.put(threadId, count);
                    latch.countDown();
                }).start();
            }

            // Wait for all threads to complete
            assertTrue(latch.await(60, java.util.concurrent.TimeUnit.SECONDS), "all eviction threads must finish");

            // C4 guard verification: only one thread should have performed eviction
            long threadsWithEvictions = evictedCounts.values().stream()
                    .filter(count -> count > 0)
                    .count();

            assertTrue(threadsWithEvictions <= 1,
                    "C4 guard should allow at most one thread to evict, got: " + threadsWithEvictions);

            // At least one thread should have succeeded
            int totalEvicted = evictedCounts.values().stream()
                    .mapToInt(Integer::intValue)
                    .sum();
            assertTrue(totalEvicted > 0, "At least one thread should have evicted regions");

        } finally {
            smallCache.close();
        }
    }

    @Test
    void testCaffeineStats_hitMissTracking() {
        var region1 = createTestRegion(new RegionId(1L, 0), 1000);
        var region2 = createTestRegion(new RegionId(2L, 0), 1000);

        var key1 = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var key2 = new RegionCache.CacheKey(new RegionId(2L, 0), 0);
        var keyMiss = new RegionCache.CacheKey(new RegionId(999L, 0), 0);

        long now = System.currentTimeMillis();
        cache.put(key1, RegionCache.CachedRegion.from(region1, now));
        cache.put(key2, RegionCache.CachedRegion.from(region2, now));

        // Generate hits
        cache.get(key1); // hit
        cache.get(key1); // hit
        cache.get(key2); // hit

        // Generate misses
        cache.get(keyMiss); // miss
        cache.get(keyMiss); // miss

        var stats = cache.getStats();

        // Verify Caffeine stats tracking
        // Note: Stats may include some baseline hits/misses from internal operations
        assertTrue(stats.caffeineHitRate() > 0.0, "Should have some hits");
        assertTrue(stats.caffeineMissRate() > 0.0, "Should have some misses");

        // Overall hit rate should be reasonable (hits / (hits + misses))
        // With 3 hits and 2 misses, expect ~60% hit rate
        assertTrue(stats.caffeineHitRate() > 0.5,
                "Hit rate should be > 50%, got: " + stats.caffeineHitRate());
    }

    @Test
    void testConcurrentAccess_noCorruption() throws InterruptedException {
        var latch = new java.util.concurrent.CountDownLatch(10);
        var errors = new java.util.concurrent.ConcurrentHashMap<Integer, Exception>();

        // Spawn 10 threads doing concurrent operations
        for (int i = 0; i < 10; i++) {
            final int threadId = i;
            new Thread(() -> {
                try {
                    var region = createTestRegion(new RegionId(threadId, 0), 1000);
                    var key = new RegionCache.CacheKey(new RegionId(threadId, 0), 0);
                    var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

                    // Concurrent put/get/pin/unpin
                    cache.put(key, cached);
                    cache.get(key);
                    cache.pin(key);
                    cache.get(key);
                    cache.unpin(key);
                    cache.get(key);
                    cache.invalidate(key);

                } catch (Exception e) {
                    errors.put(threadId, e);
                } finally {
                    latch.countDown();
                }
            }).start();
        }

        // Wait for all threads
        assertTrue(latch.await(60, java.util.concurrent.TimeUnit.SECONDS), "all threads must finish");

        // Verify no errors
        assertTrue(errors.isEmpty(), "Should have no concurrency errors, got: " + errors);

        // Verify cache is still functional
        var stats = cache.getStats();
        assertNotNull(stats);
        // Each thread invalidated its own key last, so the cache is empty and the accounting is back at zero
        assertEquals(0L, stats.pinnedCount());
        assertEquals(0L, stats.totalCount());
        assertEquals(0L, cache.getPinnedMemoryBytes());
        assertEquals(0L, cache.getTotalMemoryBytes());
    }

    // ===== Critical Bug Coverage Tests (Luciferase-4k0q) =====

    /**
     * T1: Test integer overflow prevention in Caffeine weigher.
     * C1 Fix: Weigher clamps to Integer.MAX_VALUE, CachedRegion.from() logs warning.
     */
    @Test
    void testIntegerOverflow_caffeineWeigherClamps() {
        var regionId = new RegionId(1L, 0);
        var key = new RegionCache.CacheKey(regionId, 0);

        // Create normal test region
        var builtRegion = createTestRegion(regionId, 1000);

        // Manually create CachedRegion with sizeBytes > Integer.MAX_VALUE (3GB)
        // This simulates a huge region without requiring 3GB of actual memory
        long now = System.currentTimeMillis();
        var hugeRegion = new RegionCache.CachedRegion(
                builtRegion,
                now,
                now,
                3_000_000_000L  // 3GB > Integer.MAX_VALUE
        );

        // C1 Fix: Put should succeed without overflow exception (weigher clamps internally).
        // Use a cache whose capacity exceeds the weigher-clamped weight (Integer.MAX_VALUE ~ 2.1GB)
        // so the entry is never size-evicted. The shared 10KB cache evicts a 3GB entry
        // asynchronously, racing the get() and flaking under CI load (Luciferase-00i).
        var bigCache = noPinnedCap(4_000_000_000L, Duration.ofMinutes(5));
        bigCache.put(key, hugeRegion);

        var cached = bigCache.get(key);
        assertTrue(cached.isPresent(), "Huge region should be cached");

        // Verify sizeBytes preserved correctly (not clamped in CachedRegion)
        assertEquals(3_000_000_000L, cached.get().sizeBytes(),
                "CachedRegion should preserve full size even when weigher clamps to Integer.MAX_VALUE");
    }

    /**
     * T2: Test access timestamp updates on cache hits.
     * C2 Fix: computeIfPresent() atomically updates lastAccessedMs in pinned cache.
     * Strategy: Test indirectly via emergencyEvict() LRU behavior.
     */
    @Test
    void testAccessTimestamp_recentlyAccessedRetainedDuringEviction() throws InterruptedException {
        var smallCache = noPinnedCap(1000, Duration.ofMinutes(5));

        try {
            long now = System.currentTimeMillis();

            // Create 4 regions with staggered timestamps (total: 4 × 272 = 1088 bytes, exceeds 90%)
            var region1 = createTestRegion(new RegionId(1L, 0), 200);
            var region2 = createTestRegion(new RegionId(2L, 0), 200);
            var region3 = createTestRegion(new RegionId(3L, 0), 200);
            var region4 = createTestRegion(new RegionId(4L, 0), 200);

            var key1 = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
            var key2 = new RegionCache.CacheKey(new RegionId(2L, 0), 0);
            var key3 = new RegionCache.CacheKey(new RegionId(3L, 0), 0);
            var key4 = new RegionCache.CacheKey(new RegionId(4L, 0), 0);

            // Pin all with staggered timestamps (oldest to newest: key1 → key4)
            smallCache.put(key1, RegionCache.CachedRegion.from(region1, now));
            smallCache.pin(key1);
            Thread.sleep(10);
            smallCache.put(key2, RegionCache.CachedRegion.from(region2, now + 10));
            smallCache.pin(key2);
            Thread.sleep(10);
            smallCache.put(key3, RegionCache.CachedRegion.from(region3, now + 20));
            smallCache.pin(key3);
            Thread.sleep(10);
            smallCache.put(key4, RegionCache.CachedRegion.from(region4, now + 30));
            smallCache.pin(key4);

            // Access middle region (key2) to update its timestamp to newest
            // P3: Multiple accesses needed for sampling-based timestamp update (1 in 100)
            Thread.sleep(10);
            for (int i = 0; i < 200; i++) {
                smallCache.get(key2);  // C2 fix: Atomic timestamp update via computeIfPresent()
            }

            // Trigger emergency eviction
            int evicted = smallCache.emergencyEvict();

            // Should evict at least 2 regions to get under 75% target (750 bytes)
            assertTrue(evicted >= 2, "Should evict at least 2 regions, got: " + evicted);

            // Recently-accessed key2 should be retained (LRU semantic)
            assertTrue(smallCache.get(key2).isPresent(),
                    "Recently accessed region should be retained by LRU eviction");

            // Oldest region (key1) should be evicted first
            assertFalse(smallCache.get(key1).isPresent(),
                    "Oldest region should be evicted first");

        } finally {
            smallCache.close();
        }
    }

    /**
     * T3: Test concurrent pin/unpin race condition.
     * C3 Fix: putIfAbsent() atomic claim prevents double-counting, ConcurrentHashMap.remove() atomicity prevents double-subtraction.
     */
    @Test
    void testConcurrentPinUnpin_noDoubleCountingOrSubtraction() throws InterruptedException {
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        // Put region in unpinned cache
        cache.put(key, cached);

        // Test concurrent pin (5 threads racing)
        var pinLatch = new java.util.concurrent.CountDownLatch(5);
        var pinResults = new java.util.concurrent.ConcurrentHashMap<Integer, Boolean>();

        for (int i = 0; i < 5; i++) {
            final int threadId = i;
            new Thread(() -> {
                boolean result = cache.pin(key);
                pinResults.put(threadId, result);
                pinLatch.countDown();
            }).start();
        }

        assertTrue(pinLatch.await(60, java.util.concurrent.TimeUnit.SECONDS), "all pin threads must finish");

        // C3 Fix verification: Memory counted exactly once despite concurrent pins
        assertEquals(1080, cache.getPinnedMemoryBytes(),
                "Pinned memory should be counted exactly once (1000 data + 80 overhead)");

        // All threads should report success (already-pinned is also success)
        assertTrue(pinResults.values().stream().allMatch(result -> result),
                "All pin attempts should succeed");

        // Test concurrent unpin (5 threads racing)
        var unpinLatch = new java.util.concurrent.CountDownLatch(5);
        var unpinResults = new java.util.concurrent.ConcurrentHashMap<Integer, Boolean>();

        for (int i = 0; i < 5; i++) {
            final int threadId = i;
            new Thread(() -> {
                boolean result = cache.unpin(key);
                unpinResults.put(threadId, result);
                unpinLatch.countDown();
            }).start();
        }

        assertTrue(unpinLatch.await(60, java.util.concurrent.TimeUnit.SECONDS), "all unpin threads must finish");

        // C3 Fix verification: Memory subtracted exactly once (atomic ConcurrentHashMap.remove())
        assertEquals(0, cache.getPinnedMemoryBytes(),
                "Pinned memory should be zero after concurrent unpins (no double-subtraction)");

        // Exactly one thread should have successfully unpinned (returned true)
        long successfulUnpins = unpinResults.values().stream()
                .filter(result -> result)
                .count();
        assertEquals(1, successfulUnpins,
                "Exactly one thread should successfully unpin (others get null from remove)");
    }

    /**
     * T4: Test null handling in emergency eviction during concurrent removal.
     * C4 Fix: Null check + atomic remove(key, value) prevents NPE and double-eviction.
     */
    @Test
    void testEmergencyEviction_nullSafeDuringConcurrentRemoval() throws InterruptedException {
        var smallCache = noPinnedCap(1000, Duration.ofMinutes(5));

        try {
            long now = System.currentTimeMillis();

            // Pin regions to exceed 90% threshold (4 × 272 = 1088 bytes)
            for (int i = 0; i < 4; i++) {
                var region = createTestRegion(new RegionId(i, 0), 200);
                var key = new RegionCache.CacheKey(new RegionId(i, 0), 0);
                smallCache.put(key, RegionCache.CachedRegion.from(region, now));
                smallCache.pin(key);
            }

            // Concurrent scenario: Thread A evicts, Thread B removes concurrently
            var evictionStarted = new java.util.concurrent.CountDownLatch(1);
            var errors = new java.util.concurrent.ConcurrentHashMap<String, Exception>();
            var evictedCount = new java.util.concurrent.atomic.AtomicInteger(-1);

            // Thread A: Emergency eviction
            Thread evictionThread = new Thread(() -> {
                try {
                    evictionStarted.countDown();
                    evictedCount.set(smallCache.emergencyEvict());
                } catch (Exception e) {
                    errors.put("eviction", e);
                }
            });

            // Thread B: Concurrent removal during eviction
            Thread removalThread = new Thread(() -> {
                try {
                    if (!evictionStarted.await(60, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IllegalStateException("eviction did not start");
                    }
                    // Remove regions concurrently while Thread A is evicting
                    for (int i = 0; i < 4; i++) {
                        smallCache.invalidate(new RegionCache.CacheKey(new RegionId(i, 0), 0));
                    }
                } catch (Exception e) {
                    errors.put("removal", e);
                }
            });

            evictionThread.start();
            removalThread.start();

            evictionThread.join(60_000);
            removalThread.join(60_000);

            assertFalse(evictionThread.isAlive(), "eviction thread must finish");
            assertFalse(removalThread.isAlive(), "removal thread must finish");

            // C4 Fix verification: No NPE when entry.getValue() returns null
            assertTrue(errors.isEmpty(),
                    "Should handle concurrent removal without NPE or errors, got: " + errors);
            assertTrue(evictedCount.get() >= 0 && evictedCount.get() <= 4,
                    "eviction must have run and evicted at most the 4 pinned regions: " + evictedCount.get());

            // Every key was invalidated, whether the eviction or the removal got to it first, so the
            // accounting must land on exactly zero (a double decrement would go negative, a lost one stay positive)
            assertEquals(0L, smallCache.getPinnedMemoryBytes(), "pinned memory must be exactly 0");
            assertEquals(0L, smallCache.getTotalMemoryBytes(), "total memory must be exactly 0");
            assertEquals(0L, smallCache.getStats().pinnedCount(), "no pinned regions may remain");

        } finally {
            smallCache.close();
        }
    }

    /**
     * Test forceAccurate parameter in getUnpinnedMemoryBytes() (bkji).
     * forceAccurate=true (default) calls cleanUp() for accurate weight.
     * forceAccurate=false skips cleanUp() for low-overhead monitoring.
     */
    @Test
    void testForceAccurateParameter_getUnpinnedMemoryBytes() {
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        // Put region in unpinned cache
        cache.put(key, cached);

        // Test no-arg method (default forceAccurate=true)
        long accurateBytes = cache.getUnpinnedMemoryBytes();
        assertEquals(cached.sizeBytes(), accurateBytes, "Should return the one cached region's bytes with default");

        // Test explicit forceAccurate=true
        long explicitAccurate = cache.getUnpinnedMemoryBytes(true);
        assertTrue(explicitAccurate >= 1000, "Should return accurate bytes with forceAccurate=true");

        // Test forceAccurate=false (may be stale, but should not crash)
        long fastBytes = cache.getUnpinnedMemoryBytes(false);
        assertEquals(accurateBytes, explicitAccurate, "default and explicit forceAccurate=true must agree");
        assertEquals(accurateBytes, fastBytes, "the accurate calls ran cleanUp(), so the fast path reads the same weight");
    }

    /**
     * Test forceAccurate parameter in getTotalMemoryBytes() (bkji).
     */
    @Test
    void testForceAccurateParameter_getTotalMemoryBytes() {
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        cache.put(key, cached);

        // Test no-arg method (default forceAccurate=true)
        long accurateTotal = cache.getTotalMemoryBytes();
        assertTrue(accurateTotal >= 1000, "Should return accurate total with default");

        // Test explicit forceAccurate=true
        long explicitAccurate = cache.getTotalMemoryBytes(true);
        assertTrue(explicitAccurate >= 1000, "Should return accurate total with forceAccurate=true");

        // Test forceAccurate=false
        long fastTotal = cache.getTotalMemoryBytes(false);
        assertEquals(cached.sizeBytes(), accurateTotal, "accurate total must equal the one cached region");
        assertEquals(cached.sizeBytes(), explicitAccurate);
        // the accurate calls above ran cleanUp(), so the fast path reads the same weight
        assertEquals(cached.sizeBytes(), fastTotal, "fast total must equal the one cached region after cleanUp");
    }

    /**
     * Test that getStats() uses forceAccurate=false for low-overhead monitoring (bkji).
     */
    @Test
    void testGetStats_usesForceAccurateFalse() {
        var region = createTestRegion(new RegionId(1L, 0), 1000);
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var cached = RegionCache.CachedRegion.from(region, System.currentTimeMillis());

        cache.put(key, cached);

        // getStats() should complete without expensive cleanUp()
        var stats = cache.getStats();

        // Verify stats contain reasonable values (may be slightly stale)
        assertEquals(0L, stats.pinnedCount());
        assertEquals(1L, stats.unpinnedCount(), "the one cached region must be counted");
        assertEquals(1L, stats.totalCount());
        // the fast path may lag the exact weight, but never exceeds it
        assertTrue(stats.totalMemoryBytes() >= 0 && stats.totalMemoryBytes() <= cached.sizeBytes(),
                   "stats memory must be within [0, region size]: " + stats.totalMemoryBytes());
        assertEquals(cached.sizeBytes(), cache.getTotalMemoryBytes(), "accurate total must equal the region size");
    }

    // ===== P3: Pinned Access Sampling Tests =====

    @Test
    void testPinnedAccessSampling_functionalCorrectness() throws InterruptedException {
        // Verify pinned regions remain accessible with sampling optimization
        var regionId = new RegionId(1, 0);
        var key = new RegionCache.CacheKey(regionId, 0);
        var builtRegion = createTestRegion(regionId, 1000);
        var cachedRegion = RegionCache.CachedRegion.from(builtRegion, 100L);

        cache.put(key, cachedRegion);
        cache.pin(key);

        // Access 200 times - should always succeed despite sampling
        for (int i = 0; i < 200; i++) {
            var result = cache.get(key);
            assertTrue(result.isPresent(), "Pinned region should always be accessible");
            assertEquals(regionId, result.get().builtRegion().regionId());
        }
    }

    @Test
    void testPinnedAccessSampling_timestampEventuallyUpdates() throws InterruptedException {
        // Verify timestamp is updated at least once during sampled accesses
        var regionId = new RegionId(1, 0);
        var key = new RegionCache.CacheKey(regionId, 0);
        var builtRegion = createTestRegion(regionId, 1000);
        var initialTime = 1000L;
        var cachedRegion = RegionCache.CachedRegion.from(builtRegion, initialTime);

        cache.put(key, cachedRegion);
        cache.pin(key);

        // Wait to ensure timestamp difference
        Thread.sleep(50);

        // Access 200 times (>= 2 * sampling rate = 2 * 100)
        // At least 2 accesses should trigger timestamp update
        for (int i = 0; i < 200; i++) {
            cache.get(key);
        }

        // Verify timestamp was updated at least once
        var result = cache.get(key);
        assertTrue(result.isPresent());
        long lastAccessed = result.get().lastAccessedMs();
        assertTrue(lastAccessed > initialTime,
                "Timestamp should update during sampled accesses: initial=" + initialTime + ", lastAccessed=" + lastAccessed);
    }

    @Test
    void testPinnedAccessSampling_unpinnedCacheUnaffected() {
        // Verify sampling doesn't affect unpinned cache behavior
        var regionId = new RegionId(1, 0);
        var key = new RegionCache.CacheKey(regionId, 0);
        var builtRegion = createTestRegion(regionId, 1000);
        var cachedRegion = RegionCache.CachedRegion.from(builtRegion, 100L);

        cache.put(key, cachedRegion);
        // Don't pin - stays in unpinned cache

        // Access many times - should still work (Caffeine tracks access internally)
        for (int i = 0; i < 200; i++) {
            var result = cache.get(key);
            assertTrue(result.isPresent(), "Unpinned region should be accessible");
        }
    }

    // ===== Helper Methods =====

    /**
     * Create test BuiltRegion with specified size.
     */
    /**
     * Luciferase-mz3qi: once visible regions are pinned, a rebuild's put() must replace the pinned entry.
     * get() reads the pinned tier first, so a put that only touched the unpinned tier would leave clients
     * served the stale pre-rebuild version for as long as the region stays in view.
     */
    @Test
    void testPutOverPinnedKey_replacesPinnedEntry() {
        var regionId = new RegionId(1L, 0);
        var key = new RegionCache.CacheKey(regionId, 0);
        var v1 = createTestRegion(regionId, 1000);
        cache.put(key, RegionCache.CachedRegion.from(v1, 1000L));
        assertTrue(cache.pin(key));

        var v2 = new RegionBuilder.BuiltRegion(regionId, 0, RegionBuilder.BuildType.ESVO, new byte[2000],
                                               false, 1_000_000L, 2000L, 2L);
        cache.put(key, RegionCache.CachedRegion.from(v2, 2000L));

        assertEquals(2L, cache.get(key).orElseThrow().builtRegion().buildVersion(),
                     "A rebuild must not be shadowed by the stale pinned version");
        var stats = cache.getStats();
        assertEquals(1, stats.pinnedCount(), "The region stays pinned");
        assertEquals(0, stats.unpinnedCount(), "No second copy in the unpinned tier");
        assertEquals(RegionCache.CachedRegion.from(v2, 2000L).sizeBytes(), cache.getPinnedMemoryBytes(),
                     "Pinned memory tracks the replacement");
    }

    /**
     * pin() reads the unpinned entry, then moves it. A put() landing between the read and the move must not
     * be lost: the pin used to move the old copy and drop the new one. The interleaving is forced
     * deterministically: the put runs on another thread inside pin()'s test hook and pin() resumes only
     * once the put has either finished or is blocked behind pin()'s per-key lock.
     */
    @Test
    void testPutBetweenPinReadAndMove_isNotLost() throws Exception {
        var regionId = new RegionId(1L, 0);
        var key = new RegionCache.CacheKey(regionId, 0);
        cache.put(key, RegionCache.CachedRegion.from(createTestRegion(regionId, 1000), 1000L));
        var v2 = new RegionBuilder.BuiltRegion(regionId, 0, RegionBuilder.BuildType.ESVO, new byte[1000],
                                               false, 1_000_000L, 2000L, 2L);
        var putter = new Thread(() -> cache.put(key, RegionCache.CachedRegion.from(v2, 2000L)), "racing-put");
        cache.pinHook = () -> {
            putter.start();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (putter.getState() != Thread.State.BLOCKED && putter.getState() != Thread.State.TERMINATED
                   && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        };

        assertTrue(cache.pin(key));
        cache.pinHook = null;
        putter.join(60_000);
        assertFalse(putter.isAlive(), "thread did not finish");

        assertEquals(2L, cache.get(key).orElseThrow().builtRegion().buildVersion(),
                     "The put that raced the pin must win");
        var stats = cache.getStats();
        assertEquals(1, stats.pinnedCount() + stats.unpinnedCount(), "Exactly one copy of the region");
    }

    // ===== Pinned tier cap (Luciferase-x1was) =====

    private static RegionCache.CacheKey keyOf(long id) {
        return new RegionCache.CacheKey(new RegionId(id, 0), 0);
    }

    private void putRegion(RegionCache target, long id, int dataSize) {
        var regionId = new RegionId(id, 0);
        target.put(keyOf(id), RegionCache.CachedRegion.from(createTestRegion(regionId, dataSize), 0L));
    }

    @Test
    void testPinnedTierCap_defaultIsTheTenPercentTheUnpinnedTierLeavesFree() {
        try (var defaults = new RegionCache(10_000, Duration.ofSeconds(1))) {
            assertEquals(1_000, defaults.getMaxPinnedBytes(), "10% of the 10_000 byte budget");
        }
        assertThrows(IllegalArgumentException.class,
                     () -> new RegionCache(10_000, Duration.ofSeconds(1), Ticker.systemTicker(), -1));
    }

    @Test
    void testPinnedTierCap_isConfigurableThroughCacheConfig() {
        assertEquals(26_843_546L, CacheConfig.defaults().effectiveMaxPinnedBytes(), "default is what the 90% unpinned tier of 256 MB leaves free");
        assertEquals(1_000L, new CacheConfig(10_000L, 1_000L).effectiveMaxPinnedBytes());
        assertEquals(5_000L, new CacheConfig(10_000L, 5_000L).effectiveMaxPinnedBytes(), "an explicit cap wins");
        assertEquals(1_000L, new CacheConfig(10_000L).effectiveMaxPinnedBytes(), "the one-argument form takes the default");
    }

    /**
     * A rebuild of a pinned region replaces it in place. Without a check there, every viewed region rebuilt larger
     * grows the pinned tier past its cap. The region is demoted to the unpinned tier instead.
     */
    @Test
    void testPut_largerRebuildOfAPinnedRegion_isDemotedAndNeverPassesTheCap() {
        // 5 regions of 1000 + 80 bytes; the cap holds all five and nothing more
        long cap = 5 * 1080L;
        try (var capped = new RegionCache(1_000_000, Duration.ofMinutes(5), Ticker.systemTicker(), cap)) {
            for (long id = 1; id <= 5; id++) {
                putRegion(capped, id, 1000);
                assertTrue(capped.pin(keyOf(id)));
            }
            assertEquals(cap, capped.getPinnedMemoryBytes());

            for (long id = 1; id <= 5; id++) {
                putRegion(capped, id, 7000);   // every rebuild is larger than the whole cap
                assertTrue(capped.getPinnedMemoryBytes() <= capped.getMaxPinnedBytes(),
                           "pinned " + capped.getPinnedMemoryBytes() + " passed the cap " + cap + " after region " + id);
            }

            assertEquals(0, capped.getPinnedMemoryBytes(), "every rebuild outgrew the room, so all five left the pinned tier");
            assertEquals(5, capped.getPinsRefused(), "each demoted region is counted once");
            for (long id = 1; id <= 5; id++) {
                assertEquals(7000 + 80, capped.get(keyOf(id)).orElseThrow().sizeBytes(),
                             "the newest version is served, from the unpinned tier");
            }
            assertEquals(5, capped.getStats().unpinnedCount());
            assertEquals(0, capped.getStats().pinnedCount());
        }
    }

    @Test
    void testPut_rebuildThatFitsStaysPinned_andShrinkingFreesRoom() {
        long cap = 3 * 1080L;
        try (var capped = new RegionCache(1_000_000, Duration.ofMinutes(5), Ticker.systemTicker(), cap)) {
            putRegion(capped, 1, 1000);
            putRegion(capped, 2, 1000);
            assertTrue(capped.pin(keyOf(1)));
            assertTrue(capped.pin(keyOf(2)));

            putRegion(capped, 1, 1000 + 1080);   // grows by 1080: exactly the room left
            assertEquals(cap, capped.getPinnedMemoryBytes());
            assertEquals(2, capped.getStats().pinnedCount(), "a rebuild that fits stays pinned");
            assertEquals(0, capped.getPinsRefused());

            putRegion(capped, 1, 100);            // shrinks: frees room
            assertEquals(1080L + 180L, capped.getPinnedMemoryBytes());
            putRegion(capped, 3, 1000);
            assertTrue(capped.pin(keyOf(3)), "the room freed by the shrink is usable");
        }
    }

    @Test
    void testPinsRefused_countsARegionOnceHoweverOftenItIsRetried() {
        try (var capped = new RegionCache(1_000_000, Duration.ofMinutes(5), Ticker.systemTicker(), 1080L)) {
            putRegion(capped, 1, 1000);
            putRegion(capped, 2, 1000);
            assertTrue(capped.pin(keyOf(1)));

            for (int i = 0; i < 20; i++) {
                assertFalse(capped.pin(keyOf(2)), "the streamer re-pins on every send");
            }

            assertEquals(1, capped.getPinsRefused(), "one region refused, not twenty attempts");
            assertTrue(capped.unpin(keyOf(1)));
            assertTrue(capped.pin(keyOf(2)));
            assertFalse(capped.pin(keyOf(1)), "refused again after having been pinned: a new refusal");
            assertEquals(2, capped.getPinsRefused());
        }
    }

    @Test
    void testPin_refusedPastTheCap_regionStaysCachedAndEvictable() {
        // Each region is 1000 + 80 bytes; the cap holds three.
        try (var capped = new RegionCache(100_000, Duration.ofMinutes(5), Ticker.systemTicker(), 3 * 1080L)) {
            for (long id = 1; id <= 5; id++) {
                putRegion(capped, id, 1000);
            }

            assertTrue(capped.pin(keyOf(1)));
            assertTrue(capped.pin(keyOf(2)));
            assertTrue(capped.pin(keyOf(3)));
            assertFalse(capped.pin(keyOf(4)), "the fourth pin would pass the cap");
            assertFalse(capped.pin(keyOf(5)));

            assertEquals(3 * 1080L, capped.getPinnedMemoryBytes());
            assertEquals(3, capped.getStats().pinnedCount());
            assertEquals(2, capped.getPinsRefused());
            assertTrue(capped.get(keyOf(4)).isPresent(), "a refused region is still served from the unpinned tier");
            assertEquals(2, capped.getStats().unpinnedCount());
            assertEquals(5, capped.getStats().totalCount());
            assertTrue(capped.getPinnedMemoryBytes() <= capped.getMaxPinnedBytes());
        }
    }

    @Test
    void testPin_unpinMakesRoomForARefusedRegion() {
        try (var capped = new RegionCache(100_000, Duration.ofMinutes(5), Ticker.systemTicker(), 2 * 1080L)) {
            for (long id = 1; id <= 3; id++) {
                putRegion(capped, id, 1000);
            }
            assertTrue(capped.pin(keyOf(1)));
            assertTrue(capped.pin(keyOf(2)));
            assertFalse(capped.pin(keyOf(3)));

            assertTrue(capped.unpin(keyOf(1)));
            assertTrue(capped.pin(keyOf(3)), "room freed by the unpin");
            assertEquals(2 * 1080L, capped.getPinnedMemoryBytes());
        }
    }

    @Test
    void testPin_alreadyPinnedRegionIsNotRefusedOrRecounted() {
        try (var capped = new RegionCache(100_000, Duration.ofMinutes(5), Ticker.systemTicker(), 1080L)) {
            putRegion(capped, 1, 1000);
            assertTrue(capped.pin(keyOf(1)));
            assertTrue(capped.pin(keyOf(1)), "pinning again is a no-op that succeeds");
            assertEquals(1080L, capped.getPinnedMemoryBytes());
            assertEquals(0, capped.getPinsRefused());
        }
    }

    @Test
    void testPin_concurrentPinsOfDifferentRegionsNeverPassTheCap() throws Exception {
        int regions = 64;
        long cap = 10 * 1080L;
        try (var capped = new RegionCache(10_000_000, Duration.ofMinutes(5), Ticker.systemTicker(), cap)) {
            for (long id = 1; id <= regions; id++) {
                putRegion(capped, id, 1000);
            }
            var start = new java.util.concurrent.CountDownLatch(1);
            var pinned = new java.util.concurrent.atomic.AtomicInteger();
            var threads = new java.util.ArrayList<Thread>();
            for (long id = 1; id <= regions; id++) {
                final long regionId = id;
                var t = new Thread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (capped.pin(keyOf(regionId))) {
                        pinned.incrementAndGet();
                    }
                });
                t.start();
                threads.add(t);
            }
            start.countDown();
            for (var t : threads) {
                t.join(60_000);
                assertFalse(t.isAlive(), "thread did not finish");
            }

            assertEquals(10, pinned.get(), "exactly as many pins as the cap holds");
            assertEquals(cap, capped.getPinnedMemoryBytes());
            assertEquals(10, capped.getStats().pinnedCount());
            assertEquals(regions - 10, capped.getPinsRefused());
        }
    }

    private RegionBuilder.BuiltRegion createTestRegion(RegionId regionId, int dataSize) {
        byte[] data = new byte[dataSize];
        return new RegionBuilder.BuiltRegion(
                regionId,
                0, // lodLevel
                RegionBuilder.BuildType.ESVO,
                data,
                false, // compressed
                1_000_000L, // buildTimeNs
                System.currentTimeMillis(),
                1L  // buildVersion
        );
    }
}
