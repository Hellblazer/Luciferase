/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import com.hellblazer.luciferase.simulation.ghost.GhostLayerHealth;
import com.hellblazer.luciferase.simulation.ghost.SimulationGhostEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adapter connecting GhostBoundarySync to tetrahedral bubble topology.
 * <p>
 * Integration Layer:
 * - Creates GhostBoundarySync instance for each bubble
 * - Configures ExternalBubbleTracker and GhostLayerHealth per bubble
 * - Wires ghostSender callback to in-memory channels (tetrahedral bubbles)
 * - Handles bucket-based ghost synchronization
 * <p>
 * Ghost Sync Flow:
 * 1. detectBoundaryEntities() - find entities near boundaries
 * 2. addGhost() - add ghost to GhostBoundarySync for neighbor
 * 3. onBucketComplete() - batch send ghosts to neighbors
 * 4. receiveGhosts() - receive ghost batch from neighbor
 * <p>
 * Key Differences from GridGhostSyncAdapter:
 * - Uses TetreeNeighborFinder instead of GridConfiguration
 * - A neighbour is an adjacent leaf whose bounds lie within AOI_RADIUS of this bubble's bounds, and an entity is
 *   ghosted into a neighbour when it is within AOI_RADIUS of that neighbour's bounds; both are tested on a
 *   conservative box in RDG axes ({@link #findBoundaryNeighbors}, {@link #isNearBounds}), not on a distance
 *   between centres. The margin is the constant AOI_RADIUS, not a behaviour's sensing radius, so this layer is
 *   separate from the ghost rule of RDR-024 and is used only by MultiBubbleSimulation
 * - Supports variable neighbor count (up to 70 same-level tets) instead of fixed 8
 * - Works with TetreeBubbleGrid instead of BubbleGrid
 * <p>
 * Cost per tick (a measurement, not a guarantee, and no speedup is claimed). The first review's CPU probe of PR 390
 * (9 bubbles, 200 entities, MultiBubbleSimulation) reported 1.87 ms per tick on main (no ghosts) and 8.0 ms per tick
 * on 51b5a69c (675 ghosts). What it timed is not recorded: on main the adapter returned at once for every bubble, so
 * the 1.87 ms was not the adapter's and the probe most likely timed the whole tick. Commit 69bd5b83 resolves each
 * neighbour and its bounds once per bubble per tick. A single run on the fix round's head timed the adapter alone
 * ({@code processBoundaryEntities} and {@code onBucketComplete}; one JVM, 9 bubbles, 200 entities, a FlockingBehavior
 * simulation, 60 ticks of warm-up, 200 timed ticks, under laptop load) and gave 2.05 ms per tick with 671 ghosts.
 * The two measurements time different things.
 *
 * @author hal.hildebrand
 */
public class TetreeGhostSyncAdapter {

    private static final Logger log = LoggerFactory.getLogger(TetreeGhostSyncAdapter.class);

    /**
     * Area of Interest radius for boundary detection.
     * Entities within this radius of neighbor bounds trigger ghost creation.
     * Package-private so the ghost-layer tests check against the radius the adapter uses.
     */
    static final float AOI_RADIUS = 10.0f;

    /** Cartesian to RDG: each RDG coordinate is a signed sum of the three, over sqrt(2). */
    private static final double RDG_SCALE = 1.0 / Math.sqrt(2.0);

    /** The most an RDG coordinate moves per unit of Cartesian displacement: sqrt(3) / sqrt(2). */
    private static final double RDG_STRETCH = Math.sqrt(1.5);

    private final TetreeBubbleGrid bubbleGrid;
    /**
     * Retained for constructor-API compatibility only — NOT used for neighbour resolution (RDR-018 AC-6).
     * Cross-level ghost-neighbour discovery now delegates to {@link TetreeBubbleGrid#resolveAdjacentLeafKeys},
     * which uses the grid's OWN {@link TetreeNeighborFinder} — the cache-coherent one, invalidated by
     * {@code addBubble}/{@code removeBubble} on every leaf-set change. An adapter-held finder would carry an
     * independent, never-invalidated cache, so resolving through it would be a stale-cache hazard. Kept (and
     * null-checked) so existing call sites and the null-argument contract test are unaffected.
     */
    @SuppressWarnings("unused")
    private final TetreeNeighborFinder neighborFinder;

    /**
     * Injected clock for ghost-halo timestamps. Defaults to {@link com.hellblazer.luciferase.common.time.Clock#system()};
     * tests inject a deterministic clock so ghost staleness/TTL is reproducible (Luciferase-ml7kc).
     */
    private volatile com.hellblazer.luciferase.common.time.Clock clock =
        com.hellblazer.luciferase.common.time.Clock.system();

    /**
     * Optional physics manager for entity velocity lookup (Luciferase-chmxx).
     * When non-null, real entity velocity is included in ghosts enabling dead-reckoning.
     * When null, ghosts carry zero velocity (dead-reckoning inactive for this adapter).
     */
    private volatile EntityPhysicsManager physicsManager = null;

    /** Where a dropped ghost batch is counted; null until a simulation sets it. */
    private volatile SimulationMetrics metrics = null;

    // Per-bubble ghost sync infrastructure
    private final Map<UUID, GhostBoundarySync<StringEntityID, Object>> ghostSyncByBubble;
    private final Map<UUID, ExternalBubbleTracker> trackerByBubble;
    private final Map<UUID, GhostLayerHealth> healthByBubble;

    // Ghost storage: bubbleId -> (entityId -> SimulationGhostEntity)
    private final Map<UUID, Map<String, SimulationGhostEntity<StringEntityID, Object>>> ghostsByBubble;

    /**
     * Create a ghost sync adapter for tetrahedral bubbles.
     *
     * @param bubbleGrid     Tetrahedral bubble grid topology
     * @param neighborFinder Tetree neighbor finder for topology discovery
     */
    public TetreeGhostSyncAdapter(TetreeBubbleGrid bubbleGrid, TetreeNeighborFinder neighborFinder) {
        this.bubbleGrid = Objects.requireNonNull(bubbleGrid, "BubbleGrid cannot be null");
        this.neighborFinder = Objects.requireNonNull(neighborFinder, "NeighborFinder cannot be null");

        this.ghostSyncByBubble = new ConcurrentHashMap<>();
        this.trackerByBubble = new ConcurrentHashMap<>();
        this.healthByBubble = new ConcurrentHashMap<>();
        this.ghostsByBubble = new ConcurrentHashMap<>();

        // Initialize ghost sync for all bubbles
        initializeGhostSync();

        log.info("TetreeGhostSyncAdapter initialized for {} bubbles", bubbleGrid.getBubbleCount());
    }

    /**
     * Inject a clock for ghost-halo timestamps (deterministic in tests).
     *
     * @param clock the clock to use (must not be null)
     */
    public void setClock(com.hellblazer.luciferase.common.time.Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Inject an EntityPhysicsManager for real entity velocity lookup (Luciferase-chmxx).
     * <p>
     * When set, ghosts produced by this adapter carry real velocity enabling dead-reckoning.
     * Without this, ghosts carry zero velocity.
     *
     * @param physicsManager the physics manager to use for velocity lookup (may be null to disable)
     */
    public void setPhysicsManager(EntityPhysicsManager physicsManager) {
        this.physicsManager = physicsManager;
    }

    /**
     * Count ghost batches that cannot be delivered (the destination bubble has no ghost store) in {@code metrics}.
     *
     * @param metrics the counters to use; null stops counting
     */
    public void setMetrics(SimulationMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * Process boundary entities and create ghosts for neighbors.
     * <p>
     * Called during simulation tick to detect entities near boundaries
     * and add ghosts to GhostBoundarySync for neighbor bubbles.
     *
     * @param currentBucket Current bucket number (simulation time)
     */
    public void processBoundaryEntities(long currentBucket) {
        // A bubble the grid gained since the last call (a split's child) has no ghost sync yet
        registerNewBubbles();
        for (var bubble : bubbleGrid.getAllBubbles()) {
            processBubbleBoundaryEntities(bubble, currentBucket);
        }
    }

    /**
     * Complete bucket processing and send ghost batches.
     * <p>
     * Called at end of simulation bucket to trigger ghost transmission.
     *
     * @param bucket Bucket that just completed
     */
    public void onBucketComplete(long bucket) {
        for (var entry : ghostSyncByBubble.entrySet()) {
            var bubbleId = entry.getKey();
            var ghostSync = entry.getValue();

            ghostSync.onBucketComplete(bucket);
        }

        // A bubble holds no ghost of an entity it owns, then clean up expired ghosts (TTL enforcement)
        dropGhostsOfOwnEntities();
        expireStaleGhosts(bucket);

        log.debug("Ghost sync bucket {} complete", bucket);
    }

    /**
     * Remove from each bubble the ghosts of entities that bubble now owns.
     * <p>
     * A ghost is a copy of an entity owned by another bubble. When an entity migrates into a bubble that held a ghost
     * of it (it was near the boundary it crossed, so the neighbour it crossed into was sent one), that ghost outlives
     * the migration: the sender keeps its entry and re-sends it, and nothing removed it until its TTL ran out. For up
     * to {@link GhostBoundarySync#GHOST_TTL_BUCKETS} buckets the bubble then listed the entity twice, as a real entity
     * and as a ghost of itself at an older position, and counted both. Run after the sends of the bucket, so a
     * re-sent ghost is dropped in the same bucket it arrives.
     */
    private void dropGhostsOfOwnEntities() {
        for (var bubble : bubbleGrid.getAllBubbles()) {
            var ghosts = ghostsByBubble.get(bubble.id());
            if (ghosts != null && !ghosts.isEmpty()) {
                ghosts.keySet().removeIf(bubble::hasEntity);
            }
        }
    }

    /**
     * Remove expired ghosts from storage.
     * <p>
     * Ghosts expire after GHOST_TTL_BUCKETS (5 buckets = 500ms @ 100ms/bucket): a ghost last refreshed at bucket B is
     * gone from bucket B + GHOST_TTL_BUCKETS on.
     *
     * @param currentBucket Current bucket number
     */
    private void expireStaleGhosts(long currentBucket) {
        var expirationBucket = currentBucket - GhostBoundarySync.GHOST_TTL_BUCKETS;

        // <=, as in GridGhostSyncAdapter (Luciferase-0frcy.96): a ghost of bucket B is removed once the current bucket
        // reaches B + GHOST_TTL_BUCKETS, so the oldest ghost that survives a bucket is GHOST_TTL_BUCKETS - 1 old
        for (var ghostMap : ghostsByBubble.values()) {
            ghostMap.entrySet().removeIf(entry ->
                entry.getValue().bucket() <= expirationBucket
            );
        }
    }

    /**
     * Get total ghost count across all bubbles.
     *
     * @return Sum of ghosts in all bubbles
     */
    public int getTotalGhostCount() {
        return ghostsByBubble.values().stream()
            .mapToInt(Map::size)
            .sum();
    }

    /**
     * Get ghosts for a specific bubble (for visualization/testing).
     *
     * @param bubbleId Bubble UUID
     * @return List of ghost entities in this bubble
     */
    public List<SimulationGhostEntity<StringEntityID, Object>> getGhostsForBubble(UUID bubbleId) {
        var ghosts = ghostsByBubble.get(bubbleId);
        if (ghosts == null) {
            return List.of();
        }
        return new ArrayList<>(ghosts.values());
    }

    /**
     * Get GhostLayerHealth for a bubble (for monitoring).
     *
     * @param bubbleId Bubble UUID
     * @return GhostLayerHealth instance or null
     */
    public GhostLayerHealth getHealth(UUID bubbleId) {
        return healthByBubble.get(bubbleId);
    }

    /**
     * Get ExternalBubbleTracker for a bubble (for monitoring).
     *
     * @param bubbleId Bubble UUID
     * @return ExternalBubbleTracker instance or null
     */
    public ExternalBubbleTracker getTracker(UUID bubbleId) {
        return trackerByBubble.get(bubbleId);
    }

    // ========== Private Methods ==========

    private void initializeGhostSync() {
        for (var bubble : bubbleGrid.getAllBubbles()) {
            registerBubble(bubble);
        }
    }

    /**
     * Give a bubble its ghost sync: a tracker, a health record, a ghost sender and a ghost store. Does nothing for a
     * bubble that already has one.
     * <p>
     * The adapter used to build these only in its constructor, for the bubbles the grid held then. A simulation that
     * built the adapter before its bubbles had a sync for none of them, and a split's children never got one
     * (Luciferase-pq144).
     *
     * @param bubble the bubble to register
     * @return true if the bubble was registered now, false if it already was
     */
    public synchronized boolean registerBubble(EnhancedBubble bubble) {
        Objects.requireNonNull(bubble, "bubble cannot be null");
        var bubbleId = bubble.id();
        if (ghostSyncByBubble.containsKey(bubbleId)) {
            return false;
        }

        // Create infrastructure for this bubble
        var tracker = new ExternalBubbleTracker();
        var health = new GhostLayerHealth();

        // Get actual neighbor count for this bubble
        var neighbors = findBoundaryNeighbors(bubble);
        health.setExpectedNeighbors(neighbors.size());

        // Create ghost sender callback (in-memory channel to neighbor bubble)
        var ghostSender = createGhostSender(bubbleId);

        var ghostSync = new GhostBoundarySync<StringEntityID, Object>(tracker, health, ghostSender);

        // Store instances. The ghost store goes first: a sender that targets this bubble finds it once the sync exists
        ghostsByBubble.put(bubbleId, new ConcurrentHashMap<>());
        trackerByBubble.put(bubbleId, tracker);
        healthByBubble.put(bubbleId, health);
        ghostSyncByBubble.put(bubbleId, ghostSync);

        log.debug("Initialized ghost sync for bubble {} with {} neighbors", bubbleId, neighbors.size());
        return true;
    }

    /**
     * Register every bubble the grid holds that has no ghost sync yet, and drop the ghost sync of a bubble the grid
     * no longer holds. Called by {@link #processBoundaryEntities}, and by a simulation once its bubbles exist.
     *
     * @return the number of bubbles registered now
     */
    public synchronized int registerNewBubbles() {
        int registered = 0;
        var present = new HashSet<UUID>();
        for (var bubble : bubbleGrid.getAllBubbles()) {
            present.add(bubble.id());
            if (registerBubble(bubble)) {
                registered++;
            }
        }
        for (var id : new ArrayList<>(ghostSyncByBubble.keySet())) {
            if (!present.contains(id)) {
                ghostSyncByBubble.remove(id);
                trackerByBubble.remove(id);
                healthByBubble.remove(id);
                ghostsByBubble.remove(id);
            }
        }
        return registered;
    }

    /**
     * Find boundary neighbors for a bubble using bounds-overlap detection.
     * <p>
     * Key Change from GridGhostSyncAdapter:
     * - OLD: distance(myCenter, neighborCenter) < AOI_RADIUS
     * - NEW: the bounds of the two bubbles are within AOI_RADIUS of each other ({@link #boundsWithinAoi})
     * <p>
     * A bubble's bounds are the box of its entities (Luciferase-59ui2), so the boxes of adjacent bubbles seldom
     * overlap: requiring an overlap found no neighbour for a sparse population. An entity of this bubble can be within
     * AOI_RADIUS of a neighbour's box only when the two boxes are within AOI_RADIUS of each other, so this is the
     * set that can need a ghost.
     *
     * @param bubble Bubble to find neighbors for
     * @return Set of neighbor bubble UUIDs
     */
    // Package-private for regression testing of registration-key lookup
    // (Luciferase-0frcy.60 / .85).
    Set<UUID> findBoundaryNeighbors(EnhancedBubble bubble) {
        return boundaryNeighborBounds(bubble).keySet();
    }

    /**
     * The neighbours of {@link #findBoundaryNeighbors}, each with the bounds read once. One call per bubble per tick
     * gives the per-entity loop everything it needs without another bubble or bounds lookup.
     */
    private Map<UUID, BubbleBounds> boundaryNeighborBounds(EnhancedBubble bubble) {
        var neighbors = new HashMap<UUID, BubbleBounds>();
        var myBounds = bubble.bounds();

        if (myBounds == null) {
            return neighbors; // No bounds yet (no entities)
        }

        // Look up the bubble's canonical registration TetreeKey directly from
        // the grid (O(1)/O(n) map lookup) rather than re-deriving it from the
        // current centroid every tick. Re-derivation via
        // Tet.locatePointBeyRefinementFromRoot was both a per-tick root-to-level
        // tree walk AND a correctness hazard: once a bubble's adaptive bounds
        // grow beyond the original tet, the centroid can land in a different
        // tetrahedron, yielding a key that diverges from the registration key
        // and targeting ghost sync at the wrong neighbors (Luciferase-0frcy.60 / .85).
        TetreeKey<?> myKey = bubbleGrid.getKeyForBubble(bubble.id());

        if (myKey == null) {
            log.warn("Could not determine TetreeKey for bubble {}", bubble.id());
            return neighbors;
        }

        // Resolve the REGISTERED adjacent leaves ACROSS LEVELS (RDR-018 AC-6): in a mixed-level forest a
        // refined leaf's coarse neighbour is registered one level up, and a coarse leaf's neighbour region
        // may be refined into deeper children — lucien's raw same-level findNeighbors misses both. The grid
        // up-walks/down-resolves each geometric neighbour key to the actual registered leaf so a refined
        // leaf's ghosts reach the coarser neighbour and vice-versa.
        var adjacentLeafKeys = bubbleGrid.resolveAdjacentLeafKeys(myKey);

        // Keep the leaves whose bounds are within the AOI radius of this bubble's bounds
        for (var neighborKey : adjacentLeafKeys) {
            try {
                var neighborBubble = bubbleGrid.getBubble(neighborKey);
                var neighborBounds = neighborBubble.bounds();

                if (neighborBounds != null && boundsWithinAoi(myBounds, neighborBounds)) {
                    neighbors.put(neighborBubble.id(), neighborBounds);
                }
            } catch (NoSuchElementException e) {
                // Neighbor key doesn't have a bubble - skip
                log.trace("Neighbor key {} has no bubble", neighborKey);
            }
        }

        return neighbors;
    }

    private void processBubbleBoundaryEntities(EnhancedBubble bubble, long currentBucket) {
        var bubbleId = bubble.id();
        var ghostSync = ghostSyncByBubble.get(bubbleId);

        if (ghostSync == null) {
            return;
        }

        // Stop sending what this bubble no longer holds: an entity that migrated out (or was removed) would otherwise
        // be re-sent from the old entry, at its old bucket and position, until the TTL ran out
        ghostSync.removeEntitiesIf(id -> !bubble.hasEntity(id.toString()));

        // Find neighbors that need ghosts, each with its bounds, once for all of this bubble's entities
        var neighbors = boundaryNeighborBounds(bubble);
        // The neighbour count follows the bounds, which follow the entities
        var health = healthByBubble.get(bubbleId);
        if (health != null) {
            health.setExpectedNeighbors(neighbors.size());
        }

        // Snapshot physics manager (volatile read; consistent for this call)
        var pm = this.physicsManager;

        // Check all entities in this bubble
        for (var entityRecord : bubble.getAllEntityRecords()) {
            var position = entityRecord.position();

            // Determine which neighbors need ghosts for this entity
            var neighborsNeedingGhosts = findNeighborsNeedingGhosts(position, neighbors);

            if (neighborsNeedingGhosts.isEmpty()) {
                continue;  // Entity not near any boundary
            }

            // Create ghost entity
            var entityId = new StringEntityID(entityRecord.id());
            var ghostEntity = new GhostEntityHalo<>(
                entityId,
                entityRecord.content(),
                position,
                null,  // EntityBounds not used in simulation
                bubbleId.toString(),
                clock.currentTimeMillis()  // Deterministic timestamp via injected clock (Luciferase-ml7kc)
            );

            // Resolve velocity: use physics manager if available, else zero (Luciferase-chmxx)
            Vector3f velocity;
            if (pm != null) {
                var v = pm.getVelocity(entityRecord.id());
                velocity = v != null ? v : new Vector3f(0f, 0f, 0f);
            } else {
                velocity = new Vector3f(0f, 0f, 0f);
            }

            // Add ghost for each neighbor
            for (var neighborId : neighborsNeedingGhosts) {
                ghostSync.addGhost(ghostEntity, bubbleId, neighborId, currentBucket, velocity);
            }
        }
    }

    /**
     * Determine which neighbors need ghosts for a specific entity: those whose bounds the entity is within
     * AOI_RADIUS of, tested on the conservative RDG-axis box of {@link #isNearBounds}.
     *
     * @param entityPosition    Entity position
     * @param boundaryNeighbors Neighbour bubble ids with their bounds, as {@link #boundaryNeighborBounds} resolved them
     * @return Set of neighbor UUIDs that need ghosts
     */
    private Set<UUID> findNeighborsNeedingGhosts(Point3f entityPosition, Map<UUID, BubbleBounds> boundaryNeighbors) {
        var result = new HashSet<UUID>();
        for (var neighbor : boundaryNeighbors.entrySet()) {
            if (isNearBounds(entityPosition, neighbor.getValue(), AOI_RADIUS)) {
                result.add(neighbor.getKey());
            }
        }
        return result;
    }

    /**
     * Check if a position is near (within radius) of a bounds.
     * <p>
     * Conservative check: true when the position is in the bounds or within radius of them. It used to measure the
     * distance to the centroid of the bounds' root tetrahedron, which says nothing about where the box is
     * (Luciferase-pq144).
     *
     * @param position Position to check
     * @param bounds   Bounds to check against
     * @param radius   Proximity radius
     * @return true if position is near bounds
     */
    // Package-private so the ghost-layer tests apply the test the adapter applies
    boolean isNearBounds(Point3f position, BubbleBounds bounds, float radius) {
        // The ball of radius around the position, as a box in the bounds' own (RDG) coordinates: a displacement of
        // length d moves an RDG coordinate by at most d * sqrt(3/2), and the box holds rounded coordinates, so one more
        // unit covers the rounding. A conservative test: it never misses an entity within radius of the bounds.
        double reach = radius * RDG_STRETCH + 1.0;
        double sx = position.x, sy = position.y, sz = position.z;
        double rx = (-sx + sy + sz) * RDG_SCALE;
        double ry = (sx - sy + sz) * RDG_SCALE;
        double rz = (sx + sy - sz) * RDG_SCALE;
        var lo = bounds.rdgMin();
        var hi = bounds.rdgMax();
        return rx + reach >= lo.x && rx - reach <= hi.x
               && ry + reach >= lo.y && ry - reach <= hi.y
               && rz + reach >= lo.z && rz - reach <= hi.z;
    }

    /**
     * True when two bounds are within {@link #AOI_RADIUS} of each other. One RDG unit is at most a unit of length,
     * and a displacement of length d moves an RDG coordinate by at most d * sqrt(3/2), so growing one box by
     * {@code AOI_RADIUS * sqrt(3/2)} RDG units on every side (one more for the rounding of the box's coordinates)
     * covers every point within AOI_RADIUS of it. Conservative.
     */
    private static boolean boundsWithinAoi(BubbleBounds mine, BubbleBounds other) {
        // Two rounded coordinates differ by at most the true difference plus one, and they are integers
        int margin = (int) Math.floor(AOI_RADIUS * RDG_STRETCH + 1.0);
        var lo = mine.rdgMin();
        var hi = mine.rdgMax();
        var olo = other.rdgMin();
        var ohi = other.rdgMax();
        return !(hi.x + margin < olo.x || lo.x - margin > ohi.x
                 || hi.y + margin < olo.y || lo.y - margin > ohi.y
                 || hi.z + margin < olo.z || lo.z - margin > ohi.z);
    }

    private java.util.function.BiConsumer<UUID, List<SimulationGhostEntity<StringEntityID, Object>>> createGhostSender(UUID sourceBubbleId) {
        return (neighborId, ghosts) -> {
            if (!receiveGhosts(neighborId, ghosts)) {
                log.warn("Neighbor {} not found for ghost sync from {}", neighborId, sourceBubbleId);
                return;
            }
            log.debug("Sent {} ghosts from {} to {}", ghosts.size(), sourceBubbleId, neighborId);
        };
    }

    /**
     * Store a batch of ghosts in a bubble's ghost store. Of two ghosts of one entity the one of the later bucket
     * stays, whichever arrives last: after a migration the old home's re-send (an older bucket) and the new home's
     * ghost (the current one) can both reach a third bubble, and the order they arrive in is the order of unrelated
     * maps.
     * <p>
     * On equal buckets the later arrival replaces the earlier. That is either the same sender's heartbeat of an
     * unchanged ghost, which carries the same content, or two senders that both hold the entity (the duplicate state);
     * the second lasts until the duplicate is reconciled, one tick.
     *
     * @return false if the bubble has no ghost store (the batch is dropped and counted as a send failure)
     */
    // Package-private so the arrival order can be tested directly
    boolean receiveGhosts(UUID bubbleId, List<SimulationGhostEntity<StringEntityID, Object>> ghosts) {
        var store = ghostsByBubble.get(bubbleId);
        if (store == null) {
            var counters = metrics;
            if (counters != null) {
                counters.recordGhostSendFailure();
            }
            return false;
        }
        for (var ghost : ghosts) {
            store.merge(ghost.entityId().toString(), ghost,
                        (held, arriving) -> arriving.bucket() >= held.bucket() ? arriving : held);
        }
        return true;
    }

    /** The ghost sync of a bubble, for tests that check what it still tracks. */
    GhostBoundarySync<StringEntityID, Object> ghostSync(UUID bubbleId) {
        return ghostSyncByBubble.get(bubbleId);
    }
}
