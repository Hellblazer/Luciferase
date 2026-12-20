/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages the spatial region grid and tracks entity-to-region mapping.
 * <p>
 * The world is divided into a regular octree grid at a configurable
 * level (e.g., level 4 = 16x16x16 = 4096 regions). Each region tracks
 * the entity positions it contains and a dirty flag.
 * <p>
 * <b>CRITICAL FIX C3</b>: Uses epsilon tolerance for region boundary calculations
 * to prevent floating-point precision errors from mapping entities to the wrong region.
 * <p>
 * Thread-safe: entity updates and visibility queries may occur concurrently.
 * Uses ConcurrentHashMap for region storage and CopyOnWriteArrayList for
 * entity lists (frequent reads, infrequent writes).
 *
 * @author hal.hildebrand
 */
public class AdaptiveRegionManager {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveRegionManager.class);

    /**
     * C3 FIX: Epsilon tolerance for region boundaries (relative to regionSize).
     * <p>
     * Prevents floating-point precision loss at exact boundaries. For example,
     * an entity at x=127.99999 should map to region 1 (64-127), not region 2 (128-191).
     * Adding epsilon shifts boundary entities into the correct region.
     */
    private static final float BOUNDARY_EPSILON = 1e-5f;

    /**
     * Builds of one region discarded as stale, each followed by a rebuild, before the next finished build is
     * kept even though the region changed again (Luciferase-8znoq.89). Bounds a region whose entities move
     * faster than it builds: it ships a slightly stale build and stays dirty for the backfill.
     */
    static final int MAX_STALE_DISCARDS = 3;

    private final int regionLevel;
    private final float worldMin;
    private final float worldMax;
    private final float regionSize;
    private final int regionsPerAxis;
    private final int maxEntitiesPerRegion;  // vtet: Limit to prevent unbounded accumulation

    // Region state: entity positions, dirty flag, build version
    private final ConcurrentHashMap<RegionId, RegionState> regions = new ConcurrentHashMap<>();

    // Entity-to-region reverse index for efficient updates
    private final ConcurrentHashMap<String, RegionId> entityRegionMap = new ConcurrentHashMap<>();

    private volatile Clock clock = Clock.system();

    // Backfill metrics (Luciferase-n4pik): runs that found dirty regions, builds they asked for, regions
    // they skipped for queue pressure, and the builds the latest run asked for.
    private final AtomicLong backfillRuns = new AtomicLong();
    private final AtomicLong backfillBuildsScheduled = new AtomicLong();
    private final AtomicLong backfillRegionsSkipped = new AtomicLong();
    private volatile int lastBackfillScheduled;

    // Test seams (each fires once, on the thread that completes a build)
    volatile Runnable beforeStaleCheckHook;   // before the finished build's staleness check
    volatile Runnable beforeDirtyClearHook;   // between the staleness check and the dirty clear
    volatile Runnable betweenCountAndDirtyHook;   // in markModified, after the count goes up and before the dirty mark

    // Phase 2 components (setter injection)
    private volatile RegionBuilder builder;
    private volatile RegionCache cache;

    // Phase 3 components (setter injection)
    private volatile RegionStreamer regionStreamer;

    /**
     * Create region manager from configuration.
     *
     * @param config Rendering server configuration
     */
    public AdaptiveRegionManager(RenderingServerConfig config) {
        this.regionLevel = config.regionLevel();
        this.worldMin = config.worldMin();
        this.worldMax = config.worldMax();
        this.regionsPerAxis = 1 << regionLevel;  // 2^level
        this.regionSize = (worldMax - worldMin) / regionsPerAxis;
        this.maxEntitiesPerRegion = config.maxEntitiesPerRegion();

        log.info("AdaptiveRegionManager initialized: level={}, regionsPerAxis={}, regionSize={}, worldMin={}, worldMax={}, maxEntitiesPerRegion={}",
                 regionLevel, regionsPerAxis, regionSize, worldMin, worldMax, maxEntitiesPerRegion);
    }

    /**
     * Set the clock for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Set the region builder for Phase 2 integration (setter injection).
     *
     * @param builder Region builder instance
     */
    public void setBuilder(RegionBuilder builder) {
        this.builder = builder;
        log.info("RegionBuilder wired to AdaptiveRegionManager");
    }

    /**
     * Set the region cache for Phase 2 integration (setter injection).
     *
     * @param cache Region cache instance
     */
    public void setCache(RegionCache cache) {
        this.cache = cache;
        log.info("RegionCache wired to AdaptiveRegionManager");
    }

    /**
     * Set the region streamer for Phase 3 integration (setter injection).
     *
     * @param streamer Region streamer instance
     */
    public void setRegionStreamer(RegionStreamer streamer) {
        this.regionStreamer = streamer;
        log.info("RegionStreamer wired to AdaptiveRegionManager");
    }

    /**
     * Schedule a build for a region (Phase 2).
     * <p>
     * Submits a build request to the RegionBuilder with appropriate priority.
     * Visible regions get high priority, invisible regions get low priority.
     * <p>
     * No-op if builder not wired yet.
     *
     * @param region  Region to build
     * @param visible Whether region is currently visible to clients
     */
    public void scheduleBuild(RegionId region, boolean visible) {
        if (builder == null) {
            log.debug("Builder not wired, skipping build for region {}", region);
            buildNotCompleted(region, visible, false);
            return;
        }

        var state = regions.get(region);
        if (state == null) {
            log.debug("Region {} state is null, skipping build", region);
            buildNotCompleted(region, visible, false);
            return;
        }

        // A region that holds no entity and was never built has nothing to show or to replace. One that was
        // built and has since emptied is built again with no entities: the empty frame replaces the cached
        // one, so clients stop showing entities that left (Luciferase-7qreh). Do not ask the streamer to
        // retry here; an empty region would only spend its retries.
        if (state.entities().isEmpty() && state.buildVersion().get() == 0) {
            log.debug("Region {} has no entities and was never built, skipping build", region);
            buildNotCompleted(region, visible, false);
            return;
        }

        // Check cache first. A cached build is current only while the region is clean: a dirty region
        // changed after its last build, so the cached copy is stale and the region is rebuilt.
        // The streamer is asked to retry, not just told: if the build that cached this region completed
        // before the streamer recorded its request, nothing else offers the cached frame to the client
        // that is waiting for it, and the retry does (Luciferase-n4pik).
        if (cache != null) {
            var cacheKey = new RegionCache.CacheKey(region, 0);
            if (!state.dirty().get() && cache.get(cacheKey).isPresent()) {
                log.debug("Region {} LOD 0 found in cache and clean, skipping build", region);
                buildNotCompleted(region, visible, true);
                return;
            }
        }

        // Capture modification count before build to detect concurrent entity changes.
        // If entities are modified while the build is in progress, the build result
        // is stale and must not be cached or used to clear the dirty flag.
        long modCountAtBuildStart = state.modificationCount().get();

        // Convert entities to positions
        var positions = state.entities().stream()
            .map(e -> new javax.vecmath.Point3f(e.x(), e.y(), e.z()))
            .collect(java.util.stream.Collectors.toList());

        var bounds = boundsForRegion(region);

        // Create build request
        var request = new RegionBuilder.BuildRequest(
            region,
            positions,
            bounds,
            0,  // LOD level
            visible,
            RegionBuilder.BuildType.ESVO,  // Use default type for now
            clock.currentTimeMillis()
        );

        // Submit async build
        try {
            builder.build(request).whenComplete((builtRegion, error) -> {
                if (error != null) {
                    var cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                                ? error.getCause() : error;
                    if (cause instanceof RegionBuilder.BuildQueueFullException) {
                        // An invisible build evicted to make room for a visible one: expected under load.
                        log.debug("Build for region {} evicted: {}", region, cause.getMessage());
                    } else {
                        log.error("Build failed for region {}: {}", region, cause.getMessage());
                    }
                    buildNotCompleted(region, visible, true);
                } else {
                    // Check if region was modified during the build. If so, the result is stale: do not
                    // cache it as current, and build again from the entities as they are now. After
                    // MAX_STALE_DISCARDS discards the next result is kept, so a region that keeps changing
                    // still reaches its clients; it stays dirty and the backfill rebuilds it.
                    var staleHook = beforeStaleCheckHook;
                    if (staleHook != null) {
                        beforeStaleCheckHook = null;
                        staleHook.run();
                    }
                    long currentModCount = state.modificationCount().get();
                    boolean stale = currentModCount != modCountAtBuildStart;
                    if (stale) {
                        if (state.staleDiscards().incrementAndGet() <= MAX_STALE_DISCARDS) {
                            log.debug("Region {} modified during build (modCount {} -> {}), discarding stale result and rebuilding",
                                    region, modCountAtBuildStart, currentModCount);
                            scheduleBuild(region, visible);
                            return;
                        }
                        log.debug("Region {} modified during build (modCount {} -> {}) after {} discards, keeping stale result",
                                region, modCountAtBuildStart, currentModCount, MAX_STALE_DISCARDS);
                    }
                    state.staleDiscards().set(0);

                    // A kept stale build leaves the region dirty; a current one marks it clean. An entity change
                    // can land between the check above and the clear: it increments the modification count
                    // before it sets dirty, so re-reading the count after the clear sees every change whose
                    // dirty mark the clear could have erased, and puts the mark back (compare-and-clear).
                    if (!stale) {
                        var hook = beforeDirtyClearHook;
                        if (hook != null) {
                            beforeDirtyClearHook = null;
                            hook.run();
                        }
                        state.dirty().set(false);
                        if (state.modificationCount().get() != modCountAtBuildStart) {
                            state.dirty().set(true);
                        }
                    }
                    // Stamp the monotonic build version
                    var version = state.buildVersion().incrementAndGet();
                    log.debug("Region {} built successfully (version {})", region, version);

                    // Stamp the version onto the built region (buildVersion was 0L placeholder)
                    var versionedRegion = new RegionBuilder.BuiltRegion(
                        builtRegion.regionId(), builtRegion.lodLevel(), builtRegion.type(),
                        builtRegion.serializedData(), builtRegion.compressed(),
                        builtRegion.buildTimeNs(), builtRegion.timestamp(), version);

                    // Cache the versioned built region
                    if (cache != null) {
                        var cachedRegion = RegionCache.CachedRegion.from(
                            versionedRegion,
                            clock.currentTimeMillis()
                        );
                        var cacheKey = new RegionCache.CacheKey(region, 0);
                        cache.put(cacheKey, cachedRegion);
                    }

                    // Notify RegionStreamer of build completion (Phase 3)
                    if (regionStreamer != null) {
                        regionStreamer.onRegionBuilt(region, versionedRegion);
                    }
                }
            });
        } catch (RegionBuilder.BuildQueueFullException | RegionBuilder.CircuitBreakerOpenException e) {
            log.warn("Failed to schedule build for region {}: {}", region, e.getMessage());
            buildNotCompleted(region, visible, true);
        }
    }

    /**
     * Tell the streamer that a build it asked for ended without a result, so it stops waiting for that
     * build and, when {@code retry} is set, asks again (Luciferase-8znoq.89). The streamer records a region
     * as pending from its request until {@code onRegionBuilt}; without this call every ending other than
     * success left the region pending, and the viewport diff reports a region as added only once.
     * <p>
     * Only a visible build is the streamer's own request. An invisible one is a backfill build: the next
     * backfill is its retry, and telling the streamer would clear the pending mark of a build the streamer
     * has in flight for the same region, so the next cycle would build it twice (Luciferase-n4pik).
     * <p>
     * Whatever the ending, the run of stale discards is over (Luciferase-n4pik): the next build of the
     * region starts with its full allowance.
     */
    private void buildNotCompleted(RegionId region, boolean visible, boolean retry) {
        var state = regions.get(region);
        if (state != null) {
            state.staleDiscards().set(0);
        }
        var streamer = regionStreamer;
        if (visible && streamer != null) {
            streamer.onBuildNotCompleted(region, retry);
        }
    }

    /**
     * Backfill dirty regions with low-priority invisible builds (S3).
     * <p>
     * Scans all dirty regions and schedules invisible (low-priority) builds
     * for each. This is called after wiring builder/cache to ensure all dirty
     * regions eventually get rebuilt.
     * <p>
     * No-op if builder not wired yet.
     */
    /**
     * Backfill dirty regions with low-priority builds.
     * <p>
     * xox5: Checks queue depth before submitting each build to prevent overwhelming the builder.
     * Skips regions if queue is too full (>80% of max depth).
     *
     * @return Number of regions skipped due to queue backpressure
     */
    public int backfillDirtyRegions() {
        if (builder == null) {
            log.debug("Builder not wired, skipping backfill");
            return 0;
        }

        var dirty = dirtyRegions();
        if (dirty.isEmpty()) {
            log.debug("No dirty regions to backfill");
            return 0;
        }

        log.info("Backfilling {} dirty regions with low-priority builds", dirty.size());

        int maxQueueDepth = builder.getMaxQueueDepth();
        int queueThreshold = (int) (maxQueueDepth * 0.8);
        int skipped = 0;
        int scheduled = 0;

        for (var region : dirty) {
            int currentDepth = builder.getQueueDepth();
            if (currentDepth > queueThreshold) {
                skipped++;
                if (skipped == 1) {  // Log warning only once
                    log.warn("Queue depth {} exceeds threshold {} (80% of max {}), skipping remaining dirty regions",
                            currentDepth, queueThreshold, maxQueueDepth);
                }
                continue;
            }
            scheduleBuild(region, false);  // invisible = low priority
            scheduled++;
        }

        backfillRuns.incrementAndGet();
        backfillBuildsScheduled.addAndGet(scheduled);
        backfillRegionsSkipped.addAndGet(skipped);
        lastBackfillScheduled = scheduled;

        if (skipped > 0) {
            log.warn("Skipped {} dirty regions due to queue backpressure", skipped);
        }

        return skipped;
    }

    /** Backfill runs that found at least one dirty region. */
    public long backfillRuns() {
        return backfillRuns.get();
    }

    /** Builds all backfill runs asked for. */
    public long backfillBuildsScheduled() {
        return backfillBuildsScheduled.get();
    }

    /** Dirty regions backfill runs skipped because the build queue was past 80% of its depth. */
    public long backfillRegionsSkipped() {
        return backfillRegionsSkipped.get();
    }

    /** Builds the latest backfill run asked for. */
    public int lastBackfillScheduled() {
        return lastBackfillScheduled;
    }

    /**
     * Update or add an entity position.
     * <p>
     * If the entity has moved to a different region, it is removed from the old region
     * and added to the new region. Both regions are marked dirty.
     * <p>
     * Thread-safe: concurrent entity updates are supported.
     *
     * @param entityId Entity identifier (prefixed with upstream label for multi-upstream support)
     * @param x        X coordinate
     * @param y        Y coordinate
     * @param z        Z coordinate
     * @param type     Entity type (e.g., "PREY", "PREDATOR")
     */
    public void updateEntity(String entityId, float x, float y, float z, String type) {
        // bjjn: Input validation to prevent NaN/Inf injection and unbounded data
        if (entityId == null || entityId.length() > 256) {
            throw new IllegalArgumentException("Entity ID must be non-null and <= 256 characters");
        }
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            throw new IllegalArgumentException(
                    String.format("Coordinates must be finite (not NaN/Inf): x=%f, y=%f, z=%f", x, y, z));
        }

        // Clamp coordinates to world bounds
        x = Math.max(worldMin, Math.min(worldMax, x));
        y = Math.max(worldMin, Math.min(worldMax, y));
        z = Math.max(worldMin, Math.min(worldMax, z));

        var newRegion = regionForPosition(x, y, z);
        var oldRegion = entityRegionMap.get(entityId);

        boolean oldEmptied = false;
        if (oldRegion != null && !oldRegion.equals(newRegion)) {
            // Entity crossed region boundary
            var oldState = regions.get(oldRegion);
            if (oldState != null) {
                synchronized (oldState.entities) {
                    oldState.entities.removeIf(e -> e.id().equals(entityId));
                    oldEmptied = oldState.entities.isEmpty();
                    markModified(oldState);
                }
                log.debug("Entity {} moved from region {} to {}", entityId, oldRegion, newRegion);
            }
        }

        var newState = regions.computeIfAbsent(newRegion, this::createRegionState);

        boolean newRefilled;
        // The capacity check and the subsequent add must be atomic for a given
        // region. entities is a CopyOnWriteArrayList (read-optimized, not a
        // thread-safe mutator): concurrent updateEntity() calls for different
        // ids targeting the same region could both observe size < max and both
        // add, exceeding the cap (Luciferase-0frcy.119). Serialize the
        // check-and-add on the per-region entity list.
        synchronized (newState.entities) {
            // vtet: Check entity count limit before adding new entity
            boolean isNewEntityInRegion = newState.entities.stream().noneMatch(e -> e.id().equals(entityId));
            if (isNewEntityInRegion && newState.entities.size() >= maxEntitiesPerRegion) {
                throw new IllegalStateException(String.format(
                        "Region %s has reached maximum entity limit of %d. Cannot add entity %s",
                        newRegion, maxEntitiesPerRegion, entityId));
            }
            newRefilled = newState.entities.isEmpty();

            // Update or add entity in new region
            var position = new EntityPosition(entityId, x, y, z, type);
            newState.entities.removeIf(e -> e.id().equals(entityId));  // Remove old position
            newState.entities.add(position);
            markModified(newState);
        }

        entityRegionMap.put(entityId, newRegion);

        // A built region that just emptied or refilled is rebuilt now for the clients viewing it, so they
        // do not wait for the periodic backfill (Luciferase-7qreh). The build runs after the locks above.
        if (oldEmptied) {
            occupancyChanged(oldRegion);
        }
        if (newRefilled && newState.buildVersion.get() > 0) {
            occupancyChanged(newRegion);
        }
    }

    /**
     * Mark a region dirty without changing its entities, so the next backfill rebuilds it. Used when on-demand
     * builds of a clean region keep failing: the backfill builds only dirty regions.
     *
     * @param region Region to rebuild on the next backfill; ignored if the region has no state
     */
    public void markDirty(RegionId region) {
        var state = regions.get(region);
        if (state != null) {
            state.dirty.set(true);
        }
    }

    /**
     * Record that a region's entities changed. The modification count goes up before the dirty mark is
     * set: a build that finishes in between then sees the changed count and puts the mark back, so a change
     * is never left clean (compare-and-clear in {@link #scheduleBuild}).
     */
    private void markModified(RegionState state) {
        state.modificationCount.incrementAndGet();
        var hook = betweenCountAndDirtyHook;
        if (hook != null) {
            hook.run();
        }
        state.dirty.set(true);
        state.lastModifiedMs = clock.currentTimeMillis();
    }

    /**
     * A region that was built has just become empty or non-empty. Ask the streamer to rebuild it if a
     * client is viewing it: an empty build replaces the cached frame so the client stops showing entities
     * that left, and a refill reaches the client without waiting for the backfill (Luciferase-7qreh).
     */
    private void occupancyChanged(RegionId region) {
        var state = regions.get(region);
        var streamer = regionStreamer;
        if (streamer != null && state != null && state.buildVersion.get() > 0) {
            streamer.onRegionOccupancyChanged(region);
        }
    }

    /**
     * Remove an entity from tracking.
     * <p>
     * The region containing the entity is marked dirty.
     *
     * @param entityId Entity identifier
     */
    public void removeEntity(String entityId) {
        var region = entityRegionMap.remove(entityId);
        if (region != null) {
            var state = regions.get(region);
            if (state != null) {
                boolean emptied;
                synchronized (state.entities) {
                    state.entities.removeIf(e -> e.id().equals(entityId));
                    emptied = state.entities.isEmpty();
                    markModified(state);
                }
                log.debug("Entity {} removed from region {}", entityId, region);
                if (emptied) {
                    occupancyChanged(region);
                }
            }
        }
    }

    /**
     * Determine which region contains a given position.
     * <p>
     * <b>C3 FIX</b>: Uses epsilon-based boundary handling to prevent precision loss.
     * Entities on exact boundaries are shifted into the next region using a small epsilon.
     * <p>
     * Out-of-bounds coordinates are clamped to the valid region range [0, regionsPerAxis-1].
     *
     * @param x X coordinate
     * @param y Y coordinate
     * @param z Z coordinate
     * @return RegionId for the containing region
     */
    public RegionId regionForPosition(float x, float y, float z) {
        // C3 FIX: Add epsilon to prevent boundary precision loss
        float epsilon = regionSize * BOUNDARY_EPSILON;

        int rx = (int) ((x - worldMin + epsilon) / regionSize);
        int ry = (int) ((y - worldMin + epsilon) / regionSize);
        int rz = (int) ((z - worldMin + epsilon) / regionSize);

        // Clamp to valid range [0, regionsPerAxis-1] for entities outside world bounds
        rx = Math.max(0, Math.min(regionsPerAxis - 1, rx));
        ry = Math.max(0, Math.min(regionsPerAxis - 1, ry));
        rz = Math.max(0, Math.min(regionsPerAxis - 1, rz));

        long mortonCode = MortonCurve.encode(rx, ry, rz);
        return new RegionId(mortonCode, regionLevel);
    }

    /**
     * Calculate the spatial bounds for a region.
     *
     * @param region Region identifier
     * @return Axis-aligned bounding box for the region
     */
    public RegionBounds boundsForRegion(RegionId region) {
        int[] coords = MortonCurve.decode(region.mortonCode());

        float minX = worldMin + coords[0] * regionSize;
        float minY = worldMin + coords[1] * regionSize;
        float minZ = worldMin + coords[2] * regionSize;

        float maxX = minX + regionSize;
        float maxY = minY + regionSize;
        float maxZ = minZ + regionSize;

        return new RegionBounds(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Get all regions currently marked as dirty.
     *
     * @return Set of dirty region IDs
     */
    public Set<RegionId> dirtyRegions() {
        return regions.entrySet().stream()
                      .filter(e -> e.getValue().dirty.get())
                      .map(e -> e.getKey())
                      .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Get the state for a specific region.
     * <p>
     * Returns null if the region has no entities and has never been updated.
     *
     * @param region Region identifier
     * @return Region state, or null if region is empty
     */
    public RegionState getRegionState(RegionId region) {
        return regions.get(region);
    }

    /**
     * Get all active regions (regions with entities).
     *
     * @return Set of all region IDs
     */
    public Set<RegionId> getAllRegions() {
        return regions.keySet();
    }

    /**
     * Get the size of each region (cubic).
     */
    public float regionSize() {
        return regionSize;
    }

    /**
     * Get the world minimum coordinate.
     */
    public float worldMin() {
        return worldMin;
    }

    /**
     * Get the world maximum coordinate.
     */
    public float worldMax() {
        return worldMax;
    }

    /**
     * Get the number of regions per axis.
     */
    public int regionsPerAxis() {
        return regionsPerAxis;
    }

    private RegionState createRegionState(RegionId regionId) {
        return new RegionState(
            regionId,
            new CopyOnWriteArrayList<>(),
            new AtomicBoolean(false),
            new AtomicLong(0L),
            0L
        );
    }

    /**
     * State for a single spatial region.
     * <p>
     * Thread-safe: uses CopyOnWriteArrayList for entity storage (frequent iteration,
     * infrequent modification) and AtomicBoolean/AtomicLong for flags and counters.
     */
    public static class RegionState {
        private final RegionId id;
        private final CopyOnWriteArrayList<EntityPosition> entities;
        private final AtomicBoolean dirty;
        private final AtomicLong buildVersion;
        private final AtomicLong modificationCount;
        private final AtomicInteger staleDiscards = new AtomicInteger();
        private volatile long lastModifiedMs;

        public RegionState(RegionId id,
                           CopyOnWriteArrayList<EntityPosition> entities,
                           AtomicBoolean dirty,
                           AtomicLong buildVersion,
                           long lastModifiedMs) {
            this.id = id;
            this.entities = entities;
            this.dirty = dirty;
            this.buildVersion = buildVersion;
            this.modificationCount = new AtomicLong(0);
            this.lastModifiedMs = lastModifiedMs;
        }

        public RegionId id() {
            return id;
        }

        public CopyOnWriteArrayList<EntityPosition> entities() {
            return entities;
        }

        public AtomicBoolean dirty() {
            return dirty;
        }

        public AtomicLong buildVersion() {
            return buildVersion;
        }

        /**
         * Monotonically increasing counter that increments on every entity
         * modification in this region (add, update, or remove). Used by the
         * build pipeline to detect stale build results: if the count changed
         * between build start and completion, the result is discarded to avoid
         * caching data that does not reflect the current entity state.
         */
        public AtomicLong modificationCount() {
            return modificationCount;
        }

        /**
         * Consecutive builds of this region discarded as stale; reset when a build is kept
         * (Luciferase-8znoq.89).
         */
        AtomicInteger staleDiscards() {
            return staleDiscards;
        }

        public long lastModifiedMs() {
            return lastModifiedMs;
        }
    }
}
