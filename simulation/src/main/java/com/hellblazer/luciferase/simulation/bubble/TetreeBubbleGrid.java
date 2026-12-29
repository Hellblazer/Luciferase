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

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.entity.StringEntityIDGenerator;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Organizes bubbles in a Tetree structure (replaces BubbleGrid).
 * <p>
 * This class manages a collection of {@link EnhancedBubble} instances distributed
 * throughout a 3D tetrahedral hierarchy. It provides:
 * <ul>
 *   <li><b>Bubble Creation</b> - Distribute bubbles across tree levels</li>
 *   <li><b>Neighbor Discovery</b> - Find the bubbles at topologically neighbouring keys; no bounds are compared</li>
 *   <li><b>Bounds Management</b> - Update adaptive bounds as entities move</li>
 *   <li><b>Thread-Safe Access</b> - Concurrent bubble operations</li>
 * </ul>
 * <p>
 * Architecture:
 * <ul>
 *   <li>Replaces 2D grid-based BubbleGrid with 3D tetrahedral organization</li>
 *   <li>Leverages EnhancedBubble's internal Tetree for entity management</li>
 *   <li>Maintains spatial index for BubbleLocation lookups</li>
 *   <li>Supports variable neighbor counts (up to 70 same-level tets, not fixed 8)</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class TetreeBubbleGrid {

    private final Map<TetreeKey<?>, EnhancedBubble> bubblesByKey;
    /** O(1) inverse index: bubble UUID → the TetreeKey it is registered under. Maintained in lock-step with bubblesByKey. */
    private final Map<UUID, TetreeKey<?>> keyByBubbleId = new ConcurrentHashMap<>();

    /**
     * Guards the paired {@code bubblesByKey} / {@code keyByBubbleId} mutations so the two maps are
     * updated atomically with respect to the UUID-keyed cross-map readers (Luciferase-0frcy.133).
     * <p>
     * Both maps are individually concurrent, but a reader resolving {@code bubbleId → key → bubble}
     * could observe a half-applied add/remove (key present, bubble absent, or vice versa) in the
     * window between the two map writes — surfacing as a spurious {@code null}/fail-loud on the
     * ownership path. Writers take the write lock around <em>only</em> the paired map mutation (never
     * across the spatial-index I/O); the UUID-keyed readers take the read lock so they always observe
     * a committed both-maps state. Key-keyed readers ({@code getBubble(TetreeKey)}, neighbor scans)
     * are unaffected and remain lock-free.
     */
    private final ReentrantReadWriteLock indexLock = new ReentrantReadWriteLock();
    private final Tetree<StringEntityID, BubbleLocation> spatialIndex;
    private final TetreeNeighborFinder neighborFinder;
    private final byte maxLevel;

    /**
     * The single level at which all bubbles reside when this grid was built as a spatial partition
     * (RDR-015 AC2). {@code -1} means "not a single-level partition" — the grid is empty or was built
     * via the legacy mixed-level {@link #createBubbles(int, byte, long)}. Routing/distribution query
     * directly at this level when it is {@code > 0}, instead of scanning levels.
     */
    private volatile byte partitionLevel = -1;

    /**
     * RDR-018 AC-2: the deepest level at which any leaf bubble is currently registered — the
     * "finest plausible level" watermark for deepest-leaf up-walk routing. Monotonic-up: raised by
     * {@link #addBubble} when a deeper leaf appears (e.g. a Bey split inserting level {@code L+1}
     * children), never lowered on removal (querying deeper than necessary is safe — the up-walk
     * still terminates at the correct existing leaf). {@code -1} until the grid has any bubble;
     * {@link #getMaxLeafLevel()} floors it at the base partition level.
     * <p>
     * {@link AtomicInteger} with a {@code getAndUpdate(max)} raise, NOT a plain volatile
     * check-then-set: two concurrent {@code addBubble} calls inserting leaves at different levels
     * (e.g. racing splits) must not clobber the deeper watermark with the
     * shallower write, which would make the up-walk locate too shallow and silently mis-route to a
     * coarser ancestor. Stored as an {@code int} (levels 0..21); read back as a byte.
     */
    private final java.util.concurrent.atomic.AtomicInteger maxLeafLevel = new java.util.concurrent.atomic.AtomicInteger(-1);

    /**
     * Create a new TetreeBubbleGrid.
     *
     * @param maxLevel Maximum refinement level for bubble distribution
     */
    public TetreeBubbleGrid(byte maxLevel) {
        if (maxLevel < 0 || maxLevel > 21) {
            throw new IllegalArgumentException("Max level must be 0-21, got: " + maxLevel);
        }

        this.maxLevel = maxLevel;
        this.bubblesByKey = new ConcurrentHashMap<>();
        this.spatialIndex = new Tetree<>(new StringEntityIDGenerator(), 100, maxLevel);
        this.neighborFinder = new TetreeNeighborFinder(spatialIndex);
    }

    /**
     * Create bubbles distributed throughout the tree at various levels.
     * <p>
     * Distribution Strategy:
     * <ul>
     *   <li>One bubble at level 0, which has a single cell</li>
     *   <li>The others are dealt one at a time over levels 1 to maxLevel, passing over a level whose cells are all
     *       taken</li>
     *   <li>Example: 9 bubbles with maxLevel=1 → 1 at L0, 8 at L1</li>
     *   <li>Each bubble gets a unique TetreeKey at its assigned level</li>
     * </ul>
     * The levels hold {@code 1 + 8 + ... + 8^maxLevel} cells, one bubble each: 1, 9 and 73 for levels 0, 1 and 2. A
     * larger {@code count} is refused, and the grid is left as it was.
     *
     * @param count      Number of bubbles to create
     * @param maxLevel   Maximum tree level for distribution
     * @param targetFrameMs Target frame time budget for each bubble
     * @throws IllegalArgumentException if count <= 0, maxLevel or targetFrameMs is invalid, or count is more than
     *                                  levels 0 to maxLevel hold
     * @implNote Replacing the bubbles also clears the spatial index, so no entry of a replaced bubble is left in it
     *           (Luciferase-y1llg).
     */
    public void createBubbles(int count, byte maxLevel, long targetFrameMs) {
        if (count <= 0) {
            throw new IllegalArgumentException("Count must be positive, got: " + count);
        }
        if (maxLevel < 0 || maxLevel > 21) {
            throw new IllegalArgumentException("Max level must be 0-21, got: " + maxLevel);
        }
        if (targetFrameMs <= 0) {
            throw new IllegalArgumentException("Target frame time must be positive, got: " + targetFrameMs);
        }
        var cells = cellsThroughLevel(maxLevel);
        if (count > cells) {
            throw new IllegalArgumentException(
                "Cannot create " + count + " bubbles: levels 0 to " + maxLevel + " hold " + cells);
        }

        // Clear existing bubbles. Legacy mixed-level distribution is NOT a single-level partition.
        indexLock.writeLock().lock();
        try {
            bubblesByKey.clear();
            keyByBubbleId.clear();
            spatialIndex.clear();   // its entries are the replaced bubbles' (Luciferase-y1llg)
        } finally {
            indexLock.writeLock().unlock();
        }
        partitionLevel = -1;
        maxLeafLevel.set(-1);

        var perLevel = bubblesPerLevel(count, maxLevel);

        for (byte level = 0; level < perLevel.length; level++) {
            for (int levelIndex = 0; levelIndex < perLevel[level]; levelIndex++) {
                // Generate a valid Tet at this level using levelIndex
                Tet tet = createTetAtLevel(level, levelIndex);

                // Get TetreeKey from the Tet (guaranteed valid)
                var key = tet.tmIndex();

                // Create EnhancedBubble
                var bubble = new EnhancedBubble(
                    UUID.randomUUID(),
                    level,
                    targetFrameMs
                );

                // Create BubbleLocation
                var bounds = BubbleBounds.fromTetreeKey(key);
                var location = new BubbleLocation(key, bounds);

                // Record the fixed registration cell on the bubble.
                bubble.setSpatialKey(key);

                // Register in maps — atomic to UUID-keyed readers (Luciferase-0frcy.133).
                indexLock.writeLock().lock();
                try {
                    bubblesByKey.put(key, bubble);
                    keyByBubbleId.put(bubble.id(), key);
                } finally {
                    indexLock.writeLock().unlock();
                }

                // Add to spatial index
                var coords = tet.coordinates();
                spatialIndex.insert(
                    new StringEntityID(bubble.id().toString()),
                    new javax.vecmath.Point3f(coords[0].x, coords[0].y, coords[0].z),
                    level,
                    location
                );
            }
        }
    }

    /** The cells in levels 0 to {@code maxLevel}; above level 10 that is more than any int count. */
    private static long cellsThroughLevel(byte maxLevel) {
        return maxLevel > 10 ? Long.MAX_VALUE : ((1L << (3 * maxLevel + 3)) - 1) / 7;
    }

    /**
     * How many bubbles the mixed-level distribution puts at each level: one at the root, the rest dealt one at a time
     * over the deeper levels, passing over a full one. {@code count} is no more than {@link #cellsThroughLevel}.
     */
    private static int[] bubblesPerLevel(int count, byte maxLevel) {
        var perLevel = new int[Math.min(maxLevel + 1, count)];
        perLevel[0] = 1;
        int remaining = count - 1;
        while (remaining > 0) {
            for (int level = 1; level < perLevel.length && remaining > 0; level++) {
                // 8^level cells; from level 11 up that is more than an int counts
                var cells = level <= 10 ? 1 << (3 * level) : Integer.MAX_VALUE;
                if (perLevel[level] < cells) {
                    perLevel[level]++;
                    remaining--;
                }
            }
        }
        return perLevel;
    }

    /**
     * Build the bubble grid as a SINGLE-LEVEL adjacent spatial partition tiling the
     * {@link WorldBounds} domain (RDR-015 AC2, Option B).
     * <p>
     * Unlike the legacy {@link #createBubbles(int, byte, long)} — which distributes bubbles across
     * <em>mixed</em> tree levels (an L0 root catch-all plus nested children) and is therefore not a
     * spatial partition — this method emits a set of <em>same-level</em>, face-adjacent tetrahedra
     * that tile the world domain, so an entity crossing a bubble face lands in a real neighbor bubble
     * and the migration path is well-defined.
     * <p>
     * Coordinates are placed directly into the Tetree absolute integer-coordinate space without
     * rescaling (RDR-003 / RDR-015 F5): a world coordinate {@code w} is the Tetree coordinate {@code w}.
     * <p>
     * <b>Level selection.</b> The partition level {@code L} is the <em>coarsest</em> level whose cell-edge
     * satisfies the requested granularity: {@code lengthAtLevel(L) <= WorldBounds.size() / cbrt(N)} (the
     * selection loop scans levels coarse→fine and returns the first — i.e. smallest {@code L} / largest
     * cell — that fits; finer levels also satisfy the bound but produce more cells).
     * {@code L} is clamped to {@code [1, MAX_REFINEMENT_LEVEL]} — never the L0 root.
     * <p>
     * <b>{@code granularityHint} is a hint, NOT a target count.</b> The realized bubble count is the number
     * of level-{@code L} tetrahedra whose cell AABB overlaps the world bounds (6 per covered cube), governed
     * by the power-of-two level-edge grid, and routinely <em>far exceeds</em> the hint. Worked example
     * (empirically verified): {@code WorldBounds(0,100)} with {@code granularityHint=8} gives
     * {@code cellTarget = 100/cbrt(8) = 50}; the coarsest level with {@code lengthAtLevel(L) <= 50} is
     * {@code L=16} ({@code 2^(21-16)=32}). On a 32-edge grid aligned at multiples of 32, the cubes whose
     * {@code [origin, origin+32]} span overlaps {@code [0,100]} have origins {@code {0,32,64,96}} — 4 per
     * axis, so {@code 4^3=64} cubes {@code × 6} tets = <b>384 bubbles, not 8</b> (~48× the hint). Each bubble
     * owns a 100&nbsp;Hz {@code RealTimeController} timer thread + entity store + ghost channel, so a
     * <em>larger</em> hint that lands on a coarser level is the lever for <em>fewer</em> bubbles — there is
     * no way to request an exact count. Callers needing a specific resource budget should derive the hint
     * from the realized-count relation above, or read the returned level.
     * <p>
     * <b>Seeding + tiling.</b> Seeds from the level-{@code L} tet containing the world centre, then
     * BFS over <b>same-level face neighbors</b>, including a neighbor iff its cell AABB overlaps the world
     * bounds (covering the boundary shell, not just cells whose centroid is interior). Adjacency is
     * confirmed by <b>involution reciprocity</b>
     * ({@code faceNeighbor(faceNeighbor(t,f).face()).tet() == t}), never a shared-vertex count: the
     * Bey-SFC face neighbor is non-conforming (shares 0–3 vertices — see CLAUDE.md). The in-bounds
     * level-{@code L} tet set is finite, so BFS terminates.
     * <p>
     * Replacing the bubbles also clears the spatial index, so no entry of a replaced bubble is left in it
     * (Luciferase-y1llg); the clear happens when the partition is materialized.
     *
     * @param granularityHint granularity hint {@code N} driving level selection — NOT a target count. The
     *                        realized bubble count is the number of in-bounds level-{@code L} tets and
     *                        routinely far exceeds {@code N} (see the worked example above).
     * @param worldBounds     the entity world domain to tile
     * @param targetFrameMs   per-bubble frame-time budget
     * @return the chosen partition level {@code L}
     * @throws IllegalArgumentException if {@code granularityHint <= 0} or {@code targetFrameMs <= 0}
     * @throws NullPointerException     if {@code worldBounds} is null
     */
    public byte createBubbles(int granularityHint, WorldBounds worldBounds, long targetFrameMs) {
        if (granularityHint <= 0) {
            throw new IllegalArgumentException("Granularity hint must be positive, got: " + granularityHint);
        }
        Objects.requireNonNull(worldBounds, "WorldBounds cannot be null");
        if (targetFrameMs <= 0) {
            throw new IllegalArgumentException("Target frame time must be positive, got: " + targetFrameMs);
        }
        // The Tetree coordinate domain is non-negative ([0, 2^21)); WorldBounds-Cartesian entity positions are
        // placed directly into it without rescaling (RDR-015 F1/F5). A negative world bound would yield entity
        // positions that fail Tetree.locateTetrahedron at distribution/migration time — fail loud at setup.
        if (worldBounds.min() < 0f) {
            throw new IllegalArgumentException(
                "WorldBounds.min must be >= 0 for a Tetree partition (non-negative coordinate domain), got: "
                + worldBounds.min());
        }

        var level = choosePartitionLevel(worldBounds, granularityHint);

        // Seed from the level-L tet containing the world centre.
        var centre = worldBounds.center();
        var seed = Tet.locatePointBeyRefinementFromRoot(centre, centre, centre, level);
        if (seed == null) {
            throw new IllegalArgumentException(
                "World centre " + centre + " is outside the Tetree domain [0, 2^21); check WorldBounds");
        }

        // NOTE: construction is not thread-safe; callers must build the partition before exposing the grid to
        // concurrent readers. partitionLevel is published last, so a racing reader could transiently observe an
        // empty/partial grid with partitionLevel == -1 (legacy fallback). Acceptable: MultiBubbleSimulation
        // builds the grid in its constructor, single-threaded, before tick().
        //
        // BFS over same-level reciprocal face neighbors whose CELL overlaps the world domain (so the tiling
        // covers the WorldBounds boundary shell, not just cells whose centroid is interior).
        var partition = new LinkedHashMap<TetreeKey<?>, Tet>();
        var queue = new ArrayDeque<Tet>();
        partition.put(seed.tmIndex(), seed);
        queue.add(seed);

        while (!queue.isEmpty()) {
            var current = queue.poll();
            for (int face = 0; face < 4; face++) {
                var fn = current.faceNeighbor(face);
                if (fn == null) {
                    continue; // domain boundary
                }
                // Involution reciprocity: the dual face must point back to current.
                var back = fn.tet().faceNeighbor(fn.face());
                if (back == null || !current.equals(back.tet())) {
                    continue;
                }
                var neighbor = fn.tet();
                if (!cellOverlapsBounds(neighbor, worldBounds)) {
                    continue;
                }
                var key = neighbor.tmIndex();
                if (partition.containsKey(key)) {
                    continue;
                }
                partition.put(key, neighbor);
                queue.add(neighbor);
            }
        }

        materializePartition(partition.keySet(), level, targetFrameMs);
        return level;
    }

    /**
     * Creates the six leaves of one cube: the Kuhn tetrahedra of types 0 to 5 of the cube
     * {@code [0,cubeEdge]^3}, at the level whose cube edge is {@code cubeEdge}. They tile the cube exactly,
     * so a world of that edge has no leaf outside it. Ownership is half-open: {@link #resolveLeafKey}
     * returns a leaf for every point with all coordinates in {@code [0,cubeEdge)} and null for a point on
     * one of the three upper faces (a coordinate equal to {@code cubeEdge}), which in the 48-leaf grid a
     * leaf of the next cube owns. Keep entities strictly below {@code cubeEdge}.
     * <p>
     * {@link #createBubbles(int, WorldBounds, long)} cannot give this grid: its inclusion test is a closed
     * overlap, so for the same world it also takes the seven cubes that only touch the world and returns
     * 48 leaves, 42 of them outside it.
     * <p>
     * Any bubbles already in the grid are replaced, and so are the entries of the Tetree spatial index (Luciferase-y1llg;
     * {@link #removeBubble} leaves a removed bubble's entry in place). Like the other creation methods this is not
     * thread-safe: build the grid before exposing it to concurrent readers.
     *
     * @param cubeEdge      the cube edge; it must be the cube edge of a level from 1 to the maximum
     *                      refinement level, that is a power of two from 1 to 2^20
     * @param targetFrameMs per-bubble frame-time budget
     * @return the level of the six leaves
     * @throws IllegalArgumentException if {@code cubeEdge} is not such an edge or {@code targetFrameMs <= 0}
     */
    public byte createOneCubeBubbles(float cubeEdge, long targetFrameMs) {
        byte level = levelOfCube(cubeEdge);
        materializePartition(oneCubeKeys(level), level, targetFrameMs);
        return level;
    }

    /**
     * Puts back the leaves that a grid made by {@link #createOneCubeBubbles} had after splits and collapses: one empty
     * bubble for each entry, with the identifier given. As there, bubbles already in the grid are replaced.
     *
     * @param cubeEdge      the edge the grid was made with
     * @param leaves        the leaf cells and their bubbles' identifiers
     * @param targetFrameMs per-bubble frame-time budget
     * @return the level of the six cells the grid was made with
     * @throws IllegalArgumentException if the leaves do not tile the cube, each point in one leaf; the grid is left as
     *                                  it was. Also as {@link #createOneCubeBubbles}
     */
    public byte restoreOneCubeBubbles(float cubeEdge, Map<TetreeKey<?>, UUID> leaves, long targetFrameMs) {
        byte level = levelOfCube(cubeEdge);
        // Take 8 leaves with one parent for that parent until nothing is left to take: only a tiling comes down to the
        // six cells the cube started as.
        var tiles = new HashSet<TetreeKey<?>>(leaves.keySet());
        for (byte l = Constants.getMaxRefinementLevel(); l > level; l--) {
            var children = new HashMap<TetreeKey<?>, Integer>();
            for (var iterator = tiles.iterator(); iterator.hasNext(); ) {
                var key = iterator.next();
                if (key.getLevel() == l) {
                    children.merge(Tet.tetrahedron(key).parent().tmIndex(), 1, Integer::sum);
                    iterator.remove();
                }
            }
            for (var entry : children.entrySet()) {
                if (entry.getValue() != 8 || !tiles.add(entry.getKey())) {
                    throw new IllegalArgumentException("the leaves do not tile the cube of edge " + cubeEdge + ": cell "
                                                       + entry.getKey() + " has " + entry.getValue()
                                                       + " of its 8 children" + (entry.getValue() == 8 ? " and is a leaf itself" : ""));
                }
            }
        }
        if (!tiles.equals(new HashSet<>(oneCubeKeys(level)))) {
            throw new IllegalArgumentException("the leaves do not tile the cube of edge " + cubeEdge + ": they make up "
                                               + tiles.size() + " cells that are not its six");
        }
        materializePartition(leaves, level, targetFrameMs);
        return level;
    }

    /** The level from 1 to the maximum whose cube edge is {@code cubeEdge}. */
    private static byte levelOfCube(float cubeEdge) {
        byte maxLevel = Constants.getMaxRefinementLevel();
        // Level 0 is the root tetrahedron's level, not a cube of six leaves this grid can register.
        for (byte l = 1; l <= maxLevel; l++) {
            if (Constants.lengthAtLevel(l) == cubeEdge) {
                return l;
            }
        }
        throw new IllegalArgumentException("cubeEdge must be the cube edge of a Tetree level from 1 to " + maxLevel
                                           + " (a power of two from 1 to " + Constants.lengthAtLevel((byte) 1)
                                           + "), got: " + cubeEdge);
    }

    /** The six Kuhn tetrahedra of the cube at the origin at {@code level}, by type. */
    private static List<TetreeKey<?>> oneCubeKeys(byte level) {
        var keys = new ArrayList<TetreeKey<?>>(6);
        for (byte type = 0; type < 6; type++) {
            keys.add(new Tet(0, 0, 0, level, type).tmIndex());
        }
        return keys;
    }

    /** As {@link #materializePartition(Map, byte, long)}, with a random identifier for each bubble. */
    private void materializePartition(Collection<TetreeKey<?>> keys, byte level, long targetFrameMs) {
        var ids = new LinkedHashMap<TetreeKey<?>, UUID>();
        for (var key : keys) {
            ids.put(key, UUID.randomUUID());
        }
        materializePartition(ids, level, targetFrameMs);
    }

    /** Replaces the grid's bubbles with one new bubble per entry and publishes {@code level} as that of the partition. */
    private void materializePartition(Map<TetreeKey<?>, UUID> ids, byte level, long targetFrameMs) {
        if (targetFrameMs <= 0) {
            throw new IllegalArgumentException("Target frame time must be positive, got: " + targetFrameMs);
        }
        indexLock.writeLock().lock();
        try {
            bubblesByKey.clear();
            keyByBubbleId.clear();
            spatialIndex.clear();   // its entries are the replaced bubbles' (Luciferase-y1llg)
        } finally {
            indexLock.writeLock().unlock();
        }
        // The new leaves raise it again as they are added; without this a second creation at a coarser
        // level would keep the first one's deeper level and locate every point too deep.
        maxLeafLevel.set(-1);
        neighborFinder.clearCache();
        for (var entry : ids.entrySet()) {
            var key = entry.getKey();
            addBubble(new EnhancedBubble(entry.getValue(), (byte) key.getLevel(), targetFrameMs), key);
        }

        partitionLevel = level;
    }

    /**
     * The single level at which all bubbles reside when this grid is a spatial partition (RDR-015 AC2),
     * or {@code -1} if the grid is empty or was built via the legacy mixed-level
     * {@link #createBubbles(int, byte, long)}. Routing and distribution query the Tetree directly at
     * this level instead of scanning a level range.
     *
     * @return the partition level {@code L > 0}, or {@code -1} if not a single-level partition
     */
    public byte getBaseLevel() {
        return partitionLevel;
    }

    /**
     * The finest level at which any leaf bubble is currently registered (RDR-018 AC-2). Floored at the
     * base partition level so it is always {@code >= getBaseLevel()} for a partition grid. The
     * deepest-leaf up-walk router ({@link #resolveLeafKey}) locates a position at this level, then walks
     * up to the deepest existing leaf.
     *
     * @return the deepest registered leaf level, or {@code -1} for an empty non-partition grid
     */
    public byte getMaxLeafLevel() {
        // Two independent reads (atomic watermark + volatile base); their max() composition is benign
        // under the tolerated race. resolveLeafKey does NOT run under TopologyExecutor.executionLock: its
        // callers (TetrahedralContainmentChecker, TetrahedralMigrationRouter, PredatorPreyGridSimulation) take
        // no such lock, so a split can add its children while a router reads. That is safe because the
        // watermark only rises (except across createBubbles, createOneCubeBubbles and clear(), which reset it) and
        // locating one level too shallow/deep for an in-bounds point still up-walks to the correct leaf. Floor at the base partition level so a partition grid never locates above L.
        int watermark = maxLeafLevel.get();
        byte base = partitionLevel;
        return (byte) Math.max(watermark, base);
    }

    /**
     * Resolve the leaf bubble key that owns {@code position} in the Option B mixed-level refinement
     * forest (RDR-018 AC-2).
     * <p>
     * Algorithm: locate {@code position} at the finest plausible level ({@link #getMaxLeafLevel()}),
     * then walk the parent-key chain testing {@link #containsBubble}, returning the FIRST (deepest)
     * existing leaf. The walk terminates at the base partition level — it never resolves to the L0 root
     * catch-all and never above the base level (RDR-015 R1). A position with no owning leaf (out of the
     * WorldBounds domain, or an uncovered region) returns {@code null}.
     * <p>
     * <b>Router invariants restated for Option B</b> (RDR-018 ## Decision): every point in the open
     * interior of WorldBounds is owned by exactly one leaf bubble at level {@code >= getBaseLevel()}
     * (full interior coverage, no interior overlap over the refinement forest); face-boundary ties are
     * resolved by the {@code contains12DOP} closed-simplex strict ordering, consistent with
     * {@link com.hellblazer.luciferase.lucien.tetree.Tet#tmIndex()} key derivation. A split adds the 8 Bey
     * children to the grid before it removes the parent (AC-2.5), so for the duration of a split a parent and its
     * children are both registered; the up-walk returns the deepest registered key, so a position in the parent
     * resolves to a child while the split runs and to the parent only before it. Once a split has succeeded only
     * the children remain; after a failed split the parent resolves again.
     *
     * @param tetree   the spatial index to locate against
     * @param position the position to resolve
     * @return the owning leaf's {@link TetreeKey}, or {@code null} if no leaf owns the position
     */
    public TetreeKey<?> resolveLeafKey(Tetree<?, ?> tetree, javax.vecmath.Point3f position) {
        byte base = partitionLevel;

        // Legacy non-partition grid (base == -1: built via createBubbles(int,byte,long), or empty):
        // fall back to the coarse->fine scan for the first existing bubble. No base partition level to
        // anchor an up-walk. NOTE: this is the same level-0-first pattern AC-2 replaces; it is R1-safe
        // ONLY for a single-level grid. A legacy grid whose bubbles nest (createBubbles(int,byte,long)
        // with several levels) resolves to the coarsest bubble that contains the point. Use
        // createBubbles(int, WorldBounds, long) for a partition. choosePartitionLevel starts at
        // level 1, so a partition grid never has base == 0 — only -1 reaches here.
        if (base <= 0) {
            for (byte level = 0; level <= 10; level++) {
                var tet = tetree.locateTetrahedron(position, level);
                if (tet != null && containsBubble(tet.tmIndex())) {
                    return tet.tmIndex();
                }
            }
            return null;
        }

        // Option B deepest-leaf up-walk: locate at the finest plausible level, walk up to the deepest
        // existing leaf, terminate at the base level (never the L0 catch-all — R1).
        var tet = tetree.locateTetrahedron(position, getMaxLeafLevel());
        if (tet == null) {
            // Defensive: with the current Tetree.locate() contract an in-domain (positive) position
            // always yields a Tet (out-of-WorldBounds positions resolve to an unowned anchor tet and
            // fall through to the containsBubble-miss path below). Kept in case that contract changes.
            return null;
        }
        while (true) {
            var key = tet.tmIndex();
            if (containsBubble(key)) {
                return key; // deepest existing leaf wins
            }
            if (tet.l() <= base) {
                return null; // reached the base level with no owning leaf — uncovered/out-of-bounds
            }
            tet = tet.parent();
        }
    }

    /**
     * Resolve the REGISTERED leaf keys adjacent to {@code ownKey} across the Option B mixed-level
     * refinement forest (RDR-018 AC-6 / gate O2 / RQ-5b).
     * <p>
     * lucien's {@link TetreeNeighborFinder#findNeighbors} (via {@code TetreeNeighborDetector}) returns
     * geometric neighbour keys at {@code ownKey}'s OWN level only. In a mixed-level forest that is not the
     * registered leaf set: a refined level-{@code (L+1)} child's coarse neighbour is registered one level
     * up, and a coarse level-{@code L} leaf's neighbour region may be refined into deeper children. This
     * method bridges both directions so a refined leaf's ghosts reach its coarser neighbour and vice-versa:
     * <ol>
     *   <li><b>Same-level / coarser (up-walk):</b> each same-level neighbour key is walked up its parent
     *       chain to the first registered ancestor (the deepest existing leaf owning that region),
     *       terminating at the base level. This resolves a refined child to its coarse neighbour.</li>
     *   <li><b>Finer:</b> each registered leaf deeper than {@code ownKey} is kept iff its closed tetrahedron
     *       touches {@code ownKey}'s ({@link TetTouch}). This resolves a coarse leaf to the children that
     *       refined its neighbour region, and only to those that actually touch it.</li>
     * </ol>
     * The result is the registered leaves whose closed tetrahedron touches {@code ownKey}'s (shares at least a
     * vertex): the same set seen from either side, so the relation is symmetric (Luciferase-nasdz). An
     * interior leaf of a uniform grid touches about 70 leaves. Callers may further filter by bounds overlap /
     * area-of-interest. {@code ownKey} itself is never included.
     * <p>
     * <b>Antichain assumption.</b> The set is exact when the registered leaves form an antichain, no
     * registered key being an ancestor of another. Partition grids ({@code createBubbles(int, WorldBounds, long)})
     * and the splitter, which replaces a parent by its children, keep that. A legacy grid built by
     * {@code createBubbles(int, byte, long)} can register an ancestor and its descendant together; then the
     * up-walk reports only the deepest registered ancestor of each neighbour key (a shadowed ancestor is not
     * returned) while the finer step reports every touching registered descendant, so the relation is not
     * guaranteed symmetric there.
     * <p>
     * <b>Cost.</b> The same-level keys are cached in {@link TetreeNeighborFinder} (cleared on add, remove and
     * clear), but this method is not: it does the up-walk (about one parent chain per neighbour key) and one
     * bounding-box check per registered deeper leaf on every call. Warm, that is about 10 to 20 microseconds
     * on the 48-cell grid, flat in how deep any leaf is registered.
     *
     * @param ownKey the leaf whose adjacent registered leaves to resolve
     * @return the set of registered adjacent leaf keys across levels (never includes {@code ownKey})
     * @throws NullPointerException if {@code ownKey} is null
     */
    public Set<TetreeKey<?>> resolveAdjacentLeafKeys(TetreeKey<?> ownKey) {
        return resolveAdjacentLeafKeys(ownKey, null);
    }

    /**
     * As {@link #resolveAdjacentLeafKeys(TetreeKey)}; {@code candidatesExamined}, when non-null, is told how
     * many registered deeper leaves step (2) looked at, so a test can bound the work without a clock.
     */
    Set<TetreeKey<?>> resolveAdjacentLeafKeys(TetreeKey<?> ownKey, java.util.function.IntConsumer candidatesExamined) {
        Objects.requireNonNull(ownKey, "ownKey cannot be null");
        var result    = new HashSet<TetreeKey<?>>();
        byte base     = partitionLevel;
        int  ownLevel = ownKey.getLevel();

        // Geometric same-level neighbour keys (at ownKey's level): every tet at that level sharing a face,
        // an edge or a vertex (Luciferase-nasdz made the edge and vertex part complete).
        var sameLevel = neighborFinder.findNeighbors(ownKey);

        // (1) Same-level or coarser: up-walk each neighbour key to its deepest registered ancestor.
        for (var nk : sameLevel) {
            var t = Tet.tetrahedron(nk);
            while (true) {
                var k = t.tmIndex();
                if (containsBubble(k)) {
                    result.add(k);
                    break;
                }
                if (base <= 0 || t.l() <= base) {
                    break; // no registered owner up to the base level
                }
                t = t.parent();
            }
        }

        // (2) Finer: every registered leaf deeper than ownKey whose closed tetrahedron touches ownKey's and
        //     whose ancestor at ownKey's level is a same-level neighbour (so ownKey's own registered
        //     descendants, possible only on a legacy grid, are not adjacent leaves). The cost is one
        //     bounding-box check per registered deeper leaf, whatever the level gap, so it does not depend on
        //     how deep the grid has been refined elsewhere; the ancestor walk runs only for leaves that touch.
        var own      = Tet.tetrahedron(ownKey);
        int examined = 0;
        for (var dk : bubblesByKey.keySet()) {
            if (dk.getLevel() <= ownLevel) {
                continue;
            }
            examined++;
            var deeper = Tet.tetrahedron(dk);
            if (!TetTouch.touches(own, deeper)) {
                continue;
            }
            var anc = deeper;
            while (anc.l() > ownLevel) {
                anc = anc.parent();
            }
            if (sameLevel.contains(anc.tmIndex())) {
                result.add(dk);
            }
        }
        if (candidatesExamined != null) {
            candidatesExamined.accept(examined);
        }

        result.remove(ownKey);
        return result;
    }

    /**
     * Choose the coarsest partition level whose cell-edge is no larger than
     * {@code WorldBounds.size() / cbrt(granularityHint)} (RDR-015 AC2) — i.e. cells are no coarser than the
     * requested granularity. Iterates from level 1 upward (coarse → fine) and returns the first level that
     * fits, so the partition uses the fewest cells satisfying the granularity bound. Clamped to
     * {@code [1, MAX_REFINEMENT_LEVEL]} so the partition is never the L0 root.
     */
    private static byte choosePartitionLevel(WorldBounds worldBounds, int granularityHint) {
        double cellTarget = worldBounds.size() / Math.cbrt(granularityHint);
        byte maxLevel = Constants.getMaxRefinementLevel();
        // lengthAtLevel(L) = 2^(maxLevel - L); want 2^(maxLevel - L) <= cellTarget.
        for (byte level = 1; level < maxLevel; level++) {
            if (Constants.lengthAtLevel(level) <= cellTarget) {
                return level;
            }
        }
        return maxLevel;
    }

    /**
     * True iff the tetrahedral cell's axis-aligned bounding box overlaps the world bounds. Used as the BFS
     * inclusion criterion so the partition covers the entire WorldBounds domain — including the boundary shell,
     * where a cell can contain in-bounds points (reachable by entities clamped to the world wall) while its
     * centroid lies just outside. AABB-overlap is a superset of "the cell contains an in-bounds point", so it
     * guarantees coverage (at the cost of a few empty boundary cells).
     */
    private static boolean cellOverlapsBounds(Tet tet, WorldBounds worldBounds) {
        var c = tet.coordinates();
        int minX = Math.min(Math.min(c[0].x, c[1].x), Math.min(c[2].x, c[3].x));
        int maxX = Math.max(Math.max(c[0].x, c[1].x), Math.max(c[2].x, c[3].x));
        int minY = Math.min(Math.min(c[0].y, c[1].y), Math.min(c[2].y, c[3].y));
        int maxY = Math.max(Math.max(c[0].y, c[1].y), Math.max(c[2].y, c[3].y));
        int minZ = Math.min(Math.min(c[0].z, c[1].z), Math.min(c[2].z, c[3].z));
        int maxZ = Math.max(Math.max(c[0].z, c[1].z), Math.max(c[2].z, c[3].z));
        float lo = worldBounds.min();
        float hi = worldBounds.max();
        return maxX >= lo && minX <= hi && maxY >= lo && minY <= hi && maxZ >= lo && minZ <= hi;
    }

    /**
     * Create a valid Tet at a specific level by subdividing from root.
     * This ensures all tetrahedra have valid types (0-5).
     *
     * @param level Target level
     * @param index Index at that level (which child path to take)
     * @return Valid Tet at the specified level
     */
    private Tet createTetAtLevel(byte level, int index) {
        if (level == 0) {
            // Hierarchical Tetree: Root level can only have ONE tetrahedron (type 0 at origin)
            // For S0-S5 forest approach, use CubeForest instead
            if (index > 0) {
                throw new IllegalArgumentException(
                    "Level 0 can only have 1 bubble (type 0 at origin). " +
                    "For multiple root bubbles, use CubeForest or level 1+. Got index: " + index
                );
            }
            return new Tet(0, 0, 0, (byte) 0, (byte) 0);
        }

        // For level 1+: Start from S0 root and subdivide
        var current = new Tet(0, 0, 0, (byte) 0, (byte) 0);

        // Subdivide down to target level using index as path
        for (byte l = 1; l <= level; l++) {
            // Extract child index for this level from index
            int childIndex = (index >> (3 * (level - l))) & 0x7; // Extract 3 bits for this level
            current = current.child(childIndex);
        }

        return current;
    }

    /**
     * Get the bubble at a specific TetreeKey.
     *
     * @param key TetreeKey to look up
     * @return EnhancedBubble at that key
     * @throws NoSuchElementException if no bubble exists at that key
     * @throws NullPointerException   if key is null
     */
    public EnhancedBubble getBubble(TetreeKey<?> key) {
        Objects.requireNonNull(key, "TetreeKey cannot be null");

        var bubble = bubblesByKey.get(key);
        if (bubble == null) {
            throw new NoSuchElementException("No bubble found at key: " + key);
        }
        return bubble;
    }

    /**
     * Get all topological neighbors of a bubble.
     * <p>
     * Returns EnhancedBubble objects for all neighboring TetreeKeys.
     * Neighbor count varies with position (up to 70 same-level tets for an interior tet).
     *
     * @param key TetreeKey to find neighbors for
     * @return Set of neighboring EnhancedBubbles
     * @throws NoSuchElementException if no bubble exists at key
     * @throws NullPointerException   if key is null
     */
    public Set<EnhancedBubble> getNeighbors(TetreeKey<?> key) {
        Objects.requireNonNull(key, "TetreeKey cannot be null");

        // Verify key exists
        if (!bubblesByKey.containsKey(key)) {
            throw new NoSuchElementException("No bubble found at key: " + key);
        }

        // Find neighbor keys
        var neighborKeys = neighborFinder.findNeighbors(key);

        // Convert to EnhancedBubbles (only include registered bubbles)
        var neighbors = new HashSet<EnhancedBubble>();
        for (var neighborKey : neighborKeys) {
            var neighbor = bubblesByKey.get(neighborKey);
            if (neighbor != null) {
                neighbors.add(neighbor);
            }
        }

        return neighbors;
    }

    /**
     * Get a bubble by its UUID identifier.
     * <p>
     * O(1) lookup via the inverse UUID→TetreeKey index. Equivalent to
     * {@code getBubble(getKeyForBubble(bubbleId))} but returns {@code null} when the id is absent
     * rather than throwing, for callers that treat absence as a normal case.
     *
     * @param bubbleId UUID to search for
     * @return EnhancedBubble with matching ID, or null if not found
     * @throws NullPointerException if bubbleId is null
     */
    public EnhancedBubble getBubbleById(UUID bubbleId) {
        Objects.requireNonNull(bubbleId, "Bubble ID cannot be null");

        // Read lock (Luciferase-0frcy.133): resolve id→key→bubble as an atomic snapshot so a concurrent
        // add/remove cannot expose a half-applied state (key present but bubble not yet, or vice versa).
        indexLock.readLock().lock();
        try {
            var key = keyByBubbleId.get(bubbleId);
            return key != null ? bubblesByKey.get(key) : null;
        } finally {
            indexLock.readLock().unlock();
        }
    }

    /**
     * Get the actual spatial-index registration key for a bubble by its UUID.
     * <p>
     * This is the key under which the bubble is stored in {@code bubblesByKey} —
     * i.e. the exact key {@link #addBubble(EnhancedBubble, TetreeKey)} would need
     * to re-insert the bubble at the same spatial position. Rollback bookkeeping
     * MUST use this key rather than a bubble's dynamically-tracked bounds key
     * (e.g. {@code BubbleBounds.rootKey()}), which is the level-root key and not
     * the registration key (Luciferase-0frcy.122).
     *
     * @param bubbleId UUID to look up
     * @return the registration {@link TetreeKey}, or {@code null} if the bubble is not in the grid
     * @throws NullPointerException if bubbleId is null
     */
    public TetreeKey<?> getKeyForBubble(UUID bubbleId) {
        Objects.requireNonNull(bubbleId, "Bubble ID cannot be null");
        // Read lock (Luciferase-0frcy.133): observe a committed both-maps state, so this never returns
        // a transient null mid-add (the spurious fail-loud the ownership path would otherwise hit).
        indexLock.readLock().lock();
        try {
            return keyByBubbleId.get(bubbleId);
        } finally {
            indexLock.readLock().unlock();
        }
    }

    /**
     * Get topological neighbors of a bubble by its UUID.
     * <p>
     * O(1) UUID→key resolution via the inverse index, then delegates to
     * {@link #getNeighbors(TetreeKey)}. Returns the neighbor UUIDs for consistency with callers
     * that only hold a UUID (e.g. MergeProposal.validate).
     *
     * @param bubbleId UUID of bubble to find neighbors for
     * @return Set of neighboring bubble UUIDs
     * @throws NoSuchElementException if no bubble with given UUID exists
     * @throws NullPointerException   if bubbleId is null
     */
    public Set<UUID> getNeighbors(UUID bubbleId) {
        Objects.requireNonNull(bubbleId, "Bubble ID cannot be null");

        // Read lock (Luciferase-0frcy.133) held across the WHOLE id→key→neighbors resolution so a
        // half-applied add cannot trigger a spurious NoSuchElementException, and the key→neighbor read
        // sees the same committed snapshot the key was resolved from. The lock is shared (concurrent
        // getNeighbors(UUID) readers proceed in parallel) and only blocks a writer's brief paired
        // mutation; getNeighbors(TetreeKey) takes no lock, so there is no nesting/upgrade.
        indexLock.readLock().lock();
        try {
            var key = keyByBubbleId.get(bubbleId);
            if (key == null) {
                throw new NoSuchElementException("No bubble found with ID: " + bubbleId);
            }

            // Convert neighbor bubbles to UUIDs.
            var neighborIds = new HashSet<UUID>();
            for (var neighbor : getNeighbors(key)) {
                neighborIds.add(neighbor.id());
            }
            return neighborIds;
        } finally {
            indexLock.readLock().unlock();
        }
    }

    /**
     * Get boundary neighbors for ghost synchronization.
     * <p>
     * Returns the grid's bubbles whose tetrahedra are topological neighbours of the location's key. No bounds are
     * compared, the location's or a bubble's.
     *
     * @param loc BubbleLocation to find boundary neighbors for; only its key is used
     * @return Set of EnhancedBubbles at neighbouring keys
     * @throws NullPointerException if loc is null
     */
    public Set<EnhancedBubble> getBoundaryNeighbors(BubbleLocation loc) {
        Objects.requireNonNull(loc, "BubbleLocation cannot be null");

        // The radius is not used
        var neighborKeys = neighborFinder.findBoundaryNeighbors(loc, Float.MAX_VALUE, bubblesByKey);

        // Convert to EnhancedBubbles
        var neighbors = new HashSet<EnhancedBubble>();
        for (var neighborKey : neighborKeys) {
            var neighbor = bubblesByKey.get(neighborKey);
            if (neighbor != null) {
                neighbors.add(neighbor);
            }
        }

        return neighbors;
    }

    /**
     * Rebuild a bubble's bounds now from the positions of its entities. The bounds given are not applied: a bubble
     * derives its bounds from its entities alone.
     *
     * @param key       TetreeKey of bubble to update
     * @param newBounds not used beyond the check that it is not null
     * @throws NoSuchElementException if no bubble exists at key
     * @throws NullPointerException   if key or newBounds is null
     */
    public void updateBubbleBounds(TetreeKey<?> key, BubbleBounds newBounds) {
        Objects.requireNonNull(key, "TetreeKey cannot be null");
        Objects.requireNonNull(newBounds, "New bounds cannot be null");

        var bubble = bubblesByKey.get(key);
        if (bubble == null) {
            throw new NoSuchElementException("No bubble found at key: " + key);
        }

        bubble.recalculateBounds();
    }

    /**
     * Get all bubbles in the grid.
     *
     * @return Collection of all EnhancedBubbles
     */
    public Collection<EnhancedBubble> getAllBubbles() {
        return new ArrayList<>(bubblesByKey.values());
    }

    /**
     * Get all bubbles with their TetreeKeys.
     * <p>
     * Returns an unmodifiable view of the key-to-bubble mapping for iteration.
     * This is useful for queries that need both the bubble and its spatial key.
     *
     * @return Unmodifiable map of TetreeKey to EnhancedBubble
     */
    public Map<TetreeKey<?>, EnhancedBubble> getBubblesWithKeys() {
        return Collections.unmodifiableMap(bubblesByKey);
    }

    /**
     * Get the number of bubbles in the grid.
     *
     * @return Bubble count
     */
    public int getBubbleCount() {
        return bubblesByKey.size();
    }

    /**
     * Check if a bubble exists at a given key.
     *
     * @param key TetreeKey to check
     * @return true if bubble exists, false otherwise
     */
    public boolean containsBubble(TetreeKey<?> key) {
        return bubblesByKey.containsKey(key);
    }

    /**
     * Get the TetreeNeighborFinder for direct access.
     *
     * @return TetreeNeighborFinder instance
     */
    public TetreeNeighborFinder getNeighborFinder() {
        return neighborFinder;
    }

    /**
     * Get the spatial index for direct access.
     *
     * @return Tetree spatial index
     */
    public Tetree<StringEntityID, BubbleLocation> getSpatialIndex() {
        return spatialIndex;
    }

    /**
     * Add a dynamically created bubble to the grid.
     * <p>
     * This method registers a bubble that was created outside the normal
     * createBubbles() flow, such as during a split operation. The bubble
     * and its spatial key are added to the internal data structures.
     * <p>
     * The TetreeKey should be computed based on the bubble's entity
     * distribution to ensure proper spatial indexing.
     *
     * @param bubble The EnhancedBubble to add
     * @param key    The TetreeKey for spatial indexing
     * @throws NullPointerException     if bubble or key is null
     * @throws IllegalArgumentException if a bubble already exists at this key
     */
    public void addBubble(EnhancedBubble bubble, TetreeKey<?> key) {
        Objects.requireNonNull(bubble, "Bubble cannot be null");
        Objects.requireNonNull(key, "TetreeKey cannot be null");

        // Atomic check-then-act over BOTH maps (Luciferase-0frcy.133): the duplicate-key guard, the
        // re-key guard, and the paired put must be a single critical section so concurrent adds cannot
        // both pass the guard and so no UUID-keyed reader observes a half-applied add.
        indexLock.writeLock().lock();
        try {
            if (bubblesByKey.containsKey(key)) {
                throw new IllegalArgumentException("Bubble already exists at key: " + key);
            }

            // Guard against re-keying an existing bubble id without a prior removeBubble(): if the same
            // bubble id is already registered under a DIFFERENT key, the two maps would diverge — the old
            // bubblesByKey entry would become an orphan (forward key → old bubble still present, inverse
            // id → new key). Callers that need to move a bubble must removeBubble(id) first, then addBubble.
            var existingKey = keyByBubbleId.get(bubble.id());
            if (existingKey != null && !existingKey.equals(key)) {
                throw new IllegalArgumentException(
                    "Bubble id " + bubble.id() + " is already registered under key " + existingKey
                    + ". Call removeBubble(id) before re-adding under a different key.");
            }

            // Record the fixed registration cell on the bubble so migration containment can test against it.
            bubble.setSpatialKey(key);

            // RDR-018 AC-2: raise the deepest-leaf watermark so the up-walk router locates at a level fine
            // enough to reach this leaf (monotonic-up; a Bey split inserting L+1 children raises it to L+1).
            // Atomic max so concurrent inserts at different levels cannot clobber a deeper watermark.
            int keyLevel = key.getLevel();
            maxLeafLevel.getAndUpdate(cur -> Math.max(cur, keyLevel));

            // Add to key map (forward and inverse) — atomic to readers via the write lock.
            bubblesByKey.put(key, bubble);
            keyByBubbleId.put(bubble.id(), key);
        } finally {
            indexLock.writeLock().unlock();
        }

        // Add to spatial index
        var tet = key.toTet();
        var coords = tet.coordinates();
        var location = new BubbleLocation(key, BubbleBounds.fromTetreeKey(key));

        spatialIndex.insert(
            new StringEntityID(bubble.id().toString()),
            new javax.vecmath.Point3f(coords[0].x, coords[0].y, coords[0].z),
            tet.l,
            location
        );

        // Clear neighbor cache to force recomputation
        neighborFinder.clearCache();
    }

    /**
     * Remove a bubble from the grid by its UUID.
     * <p>
     * This method removes a bubble that was previously added to the grid,
     * such as during a merge operation. The bubble is removed from all
     * internal data structures and the neighbor cache is cleared.
     * <p>
     * Note: This method does NOT check if the bubble contains entities.
     * Callers must ensure all entities are removed or migrated before
     * calling this method.
     *
     * @param bubbleId The UUID of the bubble to remove
     * @return true if the bubble was removed, false if not found
     * @throws NullPointerException if bubbleId is null
     */
    public boolean removeBubble(UUID bubbleId) {
        Objects.requireNonNull(bubbleId, "Bubble ID cannot be null");

        // O(1) lookup via inverse index — avoids the previous O(N) entrySet scan. Remove from BOTH
        // maps atomically (Luciferase-0frcy.133) so no UUID-keyed reader observes a half-applied
        // removal (inverse gone, forward still present, or vice versa).
        final TetreeKey<?> keyToRemove;
        indexLock.writeLock().lock();
        try {
            keyToRemove = keyByBubbleId.remove(bubbleId);
            if (keyToRemove != null) {
                bubblesByKey.remove(keyToRemove);
            }
        } finally {
            indexLock.writeLock().unlock();
        }

        if (keyToRemove == null) {
            return false;
        }

        // Note: Tetree spatial index does not support remove() operation.
        // The stale entry will not affect correctness since we check bubblesByKey
        // for actual bubble existence in all query methods.

        // Clear neighbor cache to force recomputation
        neighborFinder.clearCache();

        return true;
    }

    /**
     * Clear all bubbles from the grid, and the spatial index with them (Luciferase-y1llg).
     */
    public void clear() {
        indexLock.writeLock().lock();
        try {
            bubblesByKey.clear();
            keyByBubbleId.clear();
            spatialIndex.clear();   // its entries are the replaced bubbles' (Luciferase-y1llg)
        } finally {
            indexLock.writeLock().unlock();
        }
        neighborFinder.clearCache();
        partitionLevel = -1;
        maxLeafLevel.set(-1);
    }

    /**
     * Package-private test accessor: the current size of the inverse UUID→TetreeKey index.
     * <p>
     * Must equal {@link #getBubbleCount()} at all times. Exposed only for the
     * {@code TetreeBubbleGridInverseIndexTest} size-parity assertion (OBS-2 hardening).
     * Production code must not call this method.
     *
     * @return the number of entries in the inverse index
     */
    int inverseIndexSize() {
        return keyByBubbleId.size();
    }
}
