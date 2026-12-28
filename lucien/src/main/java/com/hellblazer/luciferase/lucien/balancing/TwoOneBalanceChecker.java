/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.HybridElement;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.pyramid.Pyramid;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Detects 2:1 balance constraint violations at partition boundaries.
 *
 * <p>The 2:1 balance constraint requires that adjacent elements differ by at most 1 level
 * in the spatial hierarchy. This checker finds all violations by examining ghost elements
 * (non-local boundary elements) and comparing their levels with neighboring local elements.
 *
 * <p>When a violation is detected (level difference > 1), a refinement request is generated
 * to ask the ghost's source partition for refined (subdivided) elements.
 *
 * @param <Key> spatial key type (MortonKey, TetreeKey, etc.)
 * @param <ID> entity identifier type
 * @param <Content> entity content type
 *
 * @author hal.hildebrand
 */
public class TwoOneBalanceChecker<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(TwoOneBalanceChecker.class);

    /**
     * Local refinement set (Luciferase-uhsn, B10b — D3). Violations where the LOCAL element is the coarser side
     * ({@link BalanceViolation#localNeedsRefinement()}) are NOT sent to a remote partition; the local partition must
     * subdivide its own element. Such localKeys are accumulated here by {@link #createRefinementRequests} and drained
     * by the downstream local-refinement step (m27q/B10c, which owns the actual {@code SpatialIndex} subdivide).
     *
     * <p><b>Deduplicated by design.</b> Until m27q subdivides between rounds, the same local-coarser violation
     * reappears in {@code findViolations()} every round and would be enqueued repeatedly; a coarse element bordering
     * several finer ghosts likewise yields the same localKey more than once in a single round. A set collapses both
     * to one subdivide request, so {@link #drainLocalRefinements} never returns duplicates regardless of how many
     * rounds run before the queue is drained.
     */
    private final java.util.Set<Key> localRefinementQueue = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Record representing a 2:1 balance constraint violation.
     *
     * <p>A violation occurs when a local element and adjacent ghost element differ by more than 1 level.
     *
     * @param localKey local element key
     * @param ghostKey ghost element key
     * @param localLevel local element level in spatial hierarchy
     * @param ghostLevel ghost element level
     * @param levelDifference abs(localLevel - ghostLevel), must be > 1
     * @param sourceRank rank of partition owning the ghost element
     */
    public record BalanceViolation<K extends SpatialKey<K>>(
        K localKey,
        K ghostKey,
        int localLevel,
        int ghostLevel,
        int levelDifference,
        int sourceRank
    ) {
        /**
         * Constructor with validation.
         *
         * @throws IllegalArgumentException if levelDifference <= 1 (not a violation)
         */
        public BalanceViolation {
            if (levelDifference <= 1) {
                throw new IllegalArgumentException(
                    "Level difference must be > 1 to be a violation, got " + levelDifference);
            }
        }

        /**
         * Determine which side of the violation needs refinement.
         *
         * @return true if local element needs refinement (is coarser), false if ghost needs refinement
         */
        public boolean localNeedsRefinement() {
            return localLevel < ghostLevel;
        }
    }

    /**
     * Find all 2:1 balance violations in the ghost layer.
     *
     * <p>Iterates through all ghost elements and checks for level violations with local elements.
     * For each ghost, checks its neighboring local elements for level differences > 1.
     *
     * @param ghostLayer ghost elements to check (non-local boundary elements from adjacent partitions)
     * @param forest local forest containing local elements
     * @return the violations found, each pair of local and ghost element once (empty if none)
     * @throws IllegalArgumentException if ghostLayer or forest is null
     * @implNote Every key type is probed in both directions, for local cells coarser than the ghost and finer. A
     *           MortonKey ghost's neighbours are found by code: coarser ancestors (single masked-ancestor cell) and
     *           finer descendants (the descendant code range via {@code spatialKeysInRange}, of which those that touch
     *           the ghost's cell are violations). TetreeKey and PyramidKey cells are compared by their geometry: a
     *           local leaf is a neighbour of the ghost when the two closed cells meet, by a face, an edge or a corner.
     *           A finer cell inside the ghost's own cell is not beside it; a coarser cell holding the ghost's is
     *           reported, as for Morton cells. Other key types are logged, never silently dropped.
     */
    public List<BalanceViolation<Key>> findViolations(
        GhostLayer<Key, ID, Content> ghostLayer,
        Forest<Key, ID, Content> forest
    ) {
        if (ghostLayer == null) {
            throw new IllegalArgumentException("ghostLayer cannot be null");
        }
        if (forest == null) {
            throw new IllegalArgumentException("forest cannot be null");
        }

        List<BalanceViolation<Key>> violations = new ArrayList<>();

        // Forest spatial routing for MortonKey ghosts (Luciferase-36lp): precompute each non-empty tree's
        // content-authoritative occupied bounds ONCE, so the per-(direction, level) probe can skip trees whose
        // occupied region cannot overlap the probed cell instead of scanning all trees. Built lazily — only when
        // a MortonKey ghost is actually present. Authoritative because it derives from getOccupiedBounds()
        // (actual stored cells), NOT the forest's getGlobalBounds() (maintained only on the ForestEntityManager
        // insert path); a null bounds entry means "cannot route — always probe", so routing never misses.
        List<TreeProbe<Key, ID, Content>> routableTrees = null;
        LocalCells<Key> localCells = null; // the local leaves by the cube they are in, for tetrahedra and pyramids

        // Iterate through all ghost elements
        for (var ghost : ghostLayer.getAllGhostElements()) {
            // Get ghost spatial key and level
            var ghostKey = ghost.getSpatialKey();
            int ghostLevel = ghostKey.getLevel();

            log.debug("Checking ghost element: key={}, level={}", ghostKey, ghostLevel);

            // Check each neighbor of this ghost element
            // For MortonKey, use Direction-based neighbor iteration
            if (ghostKey instanceof MortonKey mortonGhost) {
                if (routableTrees == null) {
                    routableTrees = buildRoutableTrees(forest);
                }
                checkMortonNeighborsForViolations(mortonGhost, ghostLevel, routableTrees,
                                                 ghost.getOwnerRank(), violations);
            } else if (ghostKey instanceof TetreeKey<?> || ghostKey instanceof PyramidKey) {
                // RDR-010 pi1.6: tetrahedral and pyramid (cross-shape) cells, by their geometry
                if (localCells == null) {
                    localCells = new LocalCells<>(forest);
                }
                checkCellNeighborsForViolations(ghostKey, localCells, ghost.getOwnerRank(), violations);
            } else {
                log.warn("No balance-neighbor strategy for ghost key type {}; skipping (would silently "
                         + "miss violations — file a follow-on if this key type needs balance checking)",
                         ghostKey.getClass().getSimpleName());
            }
        }

        log.debug("Found {} violations in ghost layer with {} ghost elements",
                 violations.size(), ghostLayer.getNumGhostElements());

        // A coarse cell that lies beside the ghost in several directions was found once for each
        return violations.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * A tree's spatial index paired with its content-authoritative occupied bounds (Luciferase-36lp). A
     * {@code null} bounds means the index could not report its extent and must always be probed (never skipped).
     */
    private record TreeProbe<K extends SpatialKey<K>, I extends EntityID, C>(SpatialIndex<K, I, C> index,
                                                                            VolumeBounds bounds) {
    }

    /**
     * Precompute the routable (non-empty) trees and their content-authoritative occupied bounds once per
     * {@link #findViolations} call (Luciferase-36lp). Authoritatively-empty trees (entityCount == 0) are dropped
     * entirely — they cannot hold any violating element.
     *
     * <p><b>Cost / when this wins.</b> Computing {@link SpatialIndex#getOccupiedBounds()} walks each tree's
     * occupied keys, so the precompute is O(total occupied nodes in the forest) per {@code findViolations} call —
     * NOT O(numTrees). It pays off only when probes can route trees out, i.e. a spatially-partitioned forest
     * where each tree owns a disjoint region (the distributed-balancing case): the per-(direction, level) probe
     * then skips the expensive index lookups for non-overlapping trees. For a single tree there is nothing to
     * route, so the bounds precompute is skipped entirely (every probe hits the one tree regardless). For a
     * forest of spatially-overlapping trees the bounds rarely prune, and the precompute is net overhead — a
     * future cached/incremental {@code getOccupiedBounds} would remove that cost.
     */
    private List<TreeProbe<Key, ID, Content>> buildRoutableTrees(Forest<Key, ID, Content> forest) {
        var allTrees = forest.getAllTrees();
        // Routing can only help when there is more than one tree to choose between; for a single tree, skip the
        // O(nodes) getOccupiedBounds precompute and just always-probe it (null bounds).
        boolean routable = allTrees.size() > 1;
        var result = new ArrayList<TreeProbe<Key, ID, Content>>();
        for (var tree : allTrees) {
            var index = tree.getSpatialIndex();
            if (index.entityCount() == 0) {
                continue; // authoritatively empty -> cannot contain a violating local element
            }
            // bounds may be null (no routing for this tree -> always probed): single-tree forest, or an index
            // type that does not implement getOccupiedBounds.
            result.add(new TreeProbe<>(index, routable ? index.getOccupiedBounds() : null));
        }
        return result;
    }

    /** World-space AABB of a Morton cell, derived directly from its absolute code and level. */
    private static VolumeBounds cellBounds(long mortonCode, int level) {
        int[] o = MortonCurve.decode(mortonCode);
        int cs = Constants.lengthAtLevel((byte) level);
        return new VolumeBounds(o[0], o[1], o[2], o[0] + cs, o[1] + cs, o[2] + cs);
    }

    /** A tree must be probed unless its (known) occupied bounds is spatially disjoint from the probe cell. */
    private static boolean mustProbe(VolumeBounds treeBounds, VolumeBounds probeCell) {
        return treeBounds == null || treeBounds.intersects(probeCell);
    }


    /**
     * Check MortonKey neighbors for 2:1 balance violations, routing each probe to only the trees whose occupied
     * region can overlap the probed cell (Luciferase-36lp).
     */
    @SuppressWarnings("unchecked")
    private void checkMortonNeighborsForViolations(
        MortonKey ghostKey,
        int ghostLevel,
        List<TreeProbe<Key, ID, Content>> trees,
        int sourceRank,
        List<BalanceViolation<Key>> violations
    ) {
        int neighborsChecked = 0;
        int neighborsFound = 0;
        final int maxLevel = com.hellblazer.luciferase.lucien.Constants.getMaxRefinementLevel();

        var ghostCell = cellBounds(ghostKey.getMortonCode(), ghostLevel);

        // Iterate through all possible directions
        for (var direction : MortonKey.Direction.values()) {
            MortonKey neighborAtSameLevel = ghostKey.neighbor(direction);
            if (neighborAtSameLevel == null) continue;

            // Get the Morton code of the neighbor position (independent of level)
            long neighborMortonCode = neighborAtSameLevel.getMortonCode();

            // Level-scan pruning (Luciferase-kd79): a 2:1 violation requires |localLevel - ghostLevel| > 1, so
            // levels within 1 of the ghost (ghostLevel-1, ghostLevel, ghostLevel+1) can never be violations.
            // Scan only [0, ghostLevel-2] U [ghostLevel+2, 21]; the skipped levels are behavior-equivalent (they
            // would find an element but add no violation). This bounds the per-direction scan to the two
            // violating bands instead of all 22 levels.
            //
            // COARSE-BAND ANCESTOR CODE (Luciferase-3aut item 1, fixed): MortonKey stores ABSOLUTE Morton
            // codes (the low 3*(maxLevel-level) bits of a level-`level` cell are zero — see
            // MortonKey.fromCoordinates / Constants.calculateMortonIndex). To probe whether a COARSER local
            // cell occupies this neighbor position, mask the neighbor's fine code down to that coarse cell's
            // origin; the full fine code at a coarse level is NOT a valid stored key and matched only in the
            // rare cell-aligned case, so coarse-local violations were previously missed.
            //
            // NOTE the bead's proposed `neighborMortonCode >>> (3*(ghostLevel-C))` is the *level-relative*
            // (right-justified) convention and does NOT match the absolute codes this index stores (verified:
            // for an absolute code the coarse ancestor is obtained by masking, not right-shifting — the same
            // mismatch makes MortonKey.parent()'s `>> 3` wrong for level < maxLevel; tracked in Luciferase-3avp).
            //
            // FINER-BAND DESCENDANT RANGE (Luciferase-a5nd, fixed): the finer band [ghostLevel+2, maxLevel]
            // previously probed only the neighbor code unchanged (the first-octant / min-corner descendant), so
            // a finer local element anywhere else inside the neighbor cell was missed. Under MortonKey's
            // level-first ordering the descendants of one cell at a fixed level form a CONTIGUOUS code range
            // [firstDescendantAtLevel, lastDescendantAtLevel], so probe the whole range via spatialKeysInRange.
            //
            // NUMTREES-AXIS ROUTING (Luciferase-36lp, fixed): each probe iterates only `trees` (precomputed,
            // non-empty) and skips any tree whose content-authoritative occupied bounds is spatially disjoint
            // from the probed cell — so the expensive index lookups are pruned to spatially-overlapping trees.
            for (byte level = 0; level <= maxLevel; level++) {
                if (Math.abs(level - ghostLevel) <= 1) {
                    continue; // within 1 level of the ghost -> levelDiff <= 1 -> not a violation
                }
                int levelDiff = Math.abs(level - ghostLevel); // > 1 here by the prune above
                neighborsChecked++;

                if (level < ghostLevel) {
                    // COARSE band: a single coarse-ancestor cell — mask the fine code to that cell's origin.
                    int dropBits = 3 * (maxLevel - level);
                    long coarseCode = neighborMortonCode & ~((1L << dropBits) - 1);
                    var coarseKey = new MortonKey(coarseCode, level);
                    var probeCell = cellBounds(coarseCode, level); // the coarse ancestor cube
                    for (var t : trees) {
                        if (!mustProbe(t.bounds(), probeCell)) {
                            continue; // tree's occupied region cannot overlap this coarse cell
                        }
                        if (t.index().containsSpatialKey((Key) coarseKey)) {
                            // hthxs: the 2:1 constraint applies to LEAF elements. A retained internal parent — one
                            // that has already been subdivided, so its finer children cover this boundary and
                            // satisfy 2:1 — is NOT a violation. Octree/Tetree keep the parent key in the index on
                            // subdivide, so containsSpatialKey alone re-reports the same boundary every round and
                            // the balance loop never converges (it burns maxRounds). Skip subdivided parents, but
                            // `continue` (not break) so a different tree's genuine LEAF at this coarse cell is
                            // still checked in an overlapping multi-tree forest.
                            if (t.index().hasChildren((Key) coarseKey)) {
                                continue;
                            }
                            neighborsFound++;
                            violations.add(new BalanceViolation<>((Key) coarseKey, (Key) ghostKey, level, ghostLevel,
                                                                 levelDiff, sourceRank));
                            log.debug("Coarse-local violation: local={} vs ghost level {}", coarseKey, ghostLevel);
                            break; // one coarse ancestor cell per (level, direction)
                        }
                    }
                } else {
                    // FINER band: a descendant of the neighbor cell at this level is a violating finer element if it
                    // touches the ghost's cell, by a face, an edge or a corner. One that does not is not adjacent to
                    // it, and the ghost's owner, probing from the finer side, finds nothing to refine: reporting it
                    // left a balance that could not converge. All descendants lie within the neighbor cell (at
                    // ghostLevel), so route by that cell.
                    var lo = neighborAtSameLevel.firstDescendantAtLevel(level);
                    var hi = neighborAtSameLevel.lastDescendantAtLevel(level);
                    var probeCell = cellBounds(neighborMortonCode, ghostLevel);
                    // Dedup across trees so a key present in more than one tree's index yields a single
                    // violation per (level, direction), mirroring the coarse band's one-cell-per-position rule.
                    var reported = new java.util.HashSet<Key>();
                    for (var t : trees) {
                        if (!mustProbe(t.bounds(), probeCell)) {
                            continue; // tree's occupied region cannot overlap the neighbor cell
                        }
                        var found = t.index().spatialKeysInRange((Key) lo, true, (Key) hi, true);
                        for (var localKey : found) {
                            var code = ((MortonKey) localKey).getMortonCode();
                            if (cellBounds(code, level).intersects(ghostCell) && reported.add(localKey)) {
                                neighborsFound++;
                                violations.add(new BalanceViolation<>(localKey, (Key) ghostKey, level, ghostLevel,
                                                                     levelDiff, sourceRank));
                            }
                        }
                        if (!found.isEmpty()) {
                            log.debug("Finer-local probe: {} descendant(s) at level {} vs ghost level {}",
                                     found.size(), level, ghostLevel);
                        }
                    }
                }
            }
        }

        log.debug("Checked {} neighbor positions, found {} neighbors", neighborsChecked, neighborsFound);
    }

    /**
     * Check a TetreeKey or PyramidKey ghost against the local leaves whose cells meet its cell, coarser by two levels or
     * more and finer by two or more.
     */
    private void checkCellNeighborsForViolations(Key ghostKey, LocalCells<Key> cells, int sourceRank,
                                                 List<BalanceViolation<Key>> violations) {
        var ghost = LocalCells.cellOf(ghostKey);
        if (ghost == null) {
            log.warn("Ghost key {} is no cell of its tree; it cannot be balance-checked", ghostKey);
            return;
        }
        for (var local : cells.near(ghost)) {
            var levelDiff = Math.abs(local.level() - ghost.level());
            if (levelDiff > 1 && ghost.zone().meets(local.zone())
                && !(local.level() > ghost.level() && holds(ghostKey, local.key()))) {
                violations.add(new BalanceViolation<>(local.key(), ghostKey, local.level(), ghost.level(), levelDiff,
                                                      sourceRank));
                log.debug("Violation: local level {} vs ghost level {}", local.level(), ghost.level());
            }
        }
    }

    private static <K extends SpatialKey<K>> boolean holds(K cell, K below) {
        var up = below;
        while (up != null && up.getLevel() > cell.getLevel()) {
            up = up.parent();
        }
        return cell.equals(up);
    }

    /** A cell of a tetrahedral or pyramid tree: its key, the anchor of the cube it is in, and its bounds. */
    private record Cell<K>(K key, int level, int x, int y, int z, CellZone zone) {
    }

    private record Cube(int level, int x, int y, int z) {
    }

    /** The local leaves of a forest's tetrahedral or pyramid trees, found by the cubes near a ghost's. */
    private static final class LocalCells<K extends SpatialKey<K>> {
        private final Map<Cube, List<Cell<K>>> atCube = new HashMap<>();
        private final Set<Integer> levels = new TreeSet<>();
        private final List<Cell<K>> leaves = new ArrayList<>();
        // for a ghost level, the leaves two or more levels finer by the cube of that level they are in
        private final Map<Integer, Map<Cube, List<Cell<K>>>> below = new HashMap<>();

        private <I extends EntityID, C> LocalCells(Forest<K, I, C> forest) {
            for (var tree : forest.getAllTrees()) {
                var index = tree.getSpatialIndex();
                for (var key : index.getSpatialKeys()) {
                    // hthxs: only a LEAF cell is a 2:1 element; a subdivided parent kept in the index is not one
                    if (index.hasChildren(key)) {
                        continue;
                    }
                    var cell = cellOf(key);
                    if (cell != null) {
                        leaves.add(cell);
                        levels.add(cell.level());
                        atCube.computeIfAbsent(new Cube(cell.level(), cell.x(), cell.y(), cell.z()),
                                               cube -> new ArrayList<>()).add(cell);
                    }
                }
            }
        }

        static <K extends SpatialKey<K>> Cell<K> cellOf(K key) {
            HybridElement element = key instanceof TetreeKey<?> tet ? Tet.tetrahedron(tet)
            : PyramidIndex.elementFromKey((PyramidKey) key);
            if (element == null) {
                return null;
            }
            var corners = element instanceof Pyramid pyramid ? pyramid.coordinates() : ((Tet) element).coordinates();
            return new Cell<>(key, element.level(), element.x(), element.y(), element.z(), new CellZone(corners));
        }

        /**
         * Every leaf that can meet the ghost's cell and differs from it by two levels or more, and more besides: the
         * coarser ones in the cubes that reach the ghost's cube, and the finer ones in the 27 cubes of its level around
         * it.
         */
        List<Cell<K>> near(Cell<K> ghost) {
            var near = new ArrayList<Cell<K>>();
            var side = Constants.lengthAtLevel((byte) ghost.level());
            for (var level : levels) {
                if (level >= ghost.level() - 1) {
                    break;
                }
                var wide = Constants.lengthAtLevel((byte) level.intValue());
                for (var x = Math.floorDiv(ghost.x() - 1, wide) * wide; x <= ghost.x() + side; x += wide) {
                    for (var y = Math.floorDiv(ghost.y() - 1, wide) * wide; y <= ghost.y() + side; y += wide) {
                        for (var z = Math.floorDiv(ghost.z() - 1, wide) * wide; z <= ghost.z() + side; z += wide) {
                            near.addAll(atCube.getOrDefault(new Cube(level, x, y, z), List.of()));
                        }
                    }
                }
            }
            var finer = below.computeIfAbsent(ghost.level(), this::bucketBelow);
            for (var dx = -side; dx <= side; dx += side) {
                for (var dy = -side; dy <= side; dy += side) {
                    for (var dz = -side; dz <= side; dz += side) {
                        near.addAll(finer.getOrDefault(
                        new Cube(ghost.level(), ghost.x() + dx, ghost.y() + dy, ghost.z() + dz), List.of()));
                    }
                }
            }
            return near;
        }

        private Map<Cube, List<Cell<K>>> bucketBelow(int level) {
            var mask = -Constants.lengthAtLevel((byte) level);
            var buckets = new HashMap<Cube, List<Cell<K>>>();
            for (var cell : leaves) {
                if (cell.level() > level + 1) {
                    buckets.computeIfAbsent(new Cube(level, cell.x() & mask, cell.y() & mask, cell.z() & mask),
                                            cube -> new ArrayList<>()).add(cell);
                }
            }
            return buckets;
        }
    }

    /**
     * Create refinement requests from detected violations (Luciferase-w3lm, B10a).
     *
     * <p>Groups violations by the rank owning the ghost element ({@link BalanceViolation#sourceRank}) and emits one
     * refinement request per remote partition, each carrying the boundary keys and the maximum level seen in that
     * group. Adapted from {@code CrossPartitionBalancePhase.identifyRefinementNeeds} and {@code t8_forest_balance.cxx}.
     *
     * <p><b>Placeholders deferred to B10b</b> ({@code Luciferase-uhsn}, {@code RefinementCoordinator}): each request
     * is stamped {@code requesterTreeId=0L} and {@code roundNumber=0}. These are pre-coordinator placeholders — the
     * coordinator overwrites them with the partner tree id and the actual Allreduce-LAND convergence round before the
     * request goes on the wire. Do not interpret {@code roundNumber==0} from this method as a real round.
     *
     * <p><b>Refinement-direction semantics deferred to B10b/B10c:</b> {@code boundaryKeys} bundles both the local and
     * ghost key of every violation (per the B10a design and matching {@code CrossPartitionBalancePhase}). Whether the
     * remote should refine its (ghost) side, or only violations with {@code !localNeedsRefinement()} should produce a
     * remote request at all, is a wire-protocol decision owned by B10b ({@code buildRequestsForPartner}) /
     * B10c ({@code applyRefinementResponses}), not by this grouping step. See {@code Luciferase-uhsn}.
     *
     * @param violations list of balance violations to process
     * @param timestamp   current timestamp (for request metadata)
     * @param localRank   the local partition rank making the request — becomes {@link RefinementRequest#requesterRank}
     *                    so the remote knows who to reply to (NOT the coordinator/initiator rank)
     * @return list of refinement requests to send to remote partitions; empty if there are no violations
     */
    public List<RefinementRequest<Key>> createRefinementRequests(
        List<BalanceViolation<Key>> violations,
        long timestamp,
        int localRank
    ) {
        if (violations == null || violations.isEmpty()) {
            return new ArrayList<>();
        }

        // D3 (Luciferase-uhsn): partition violations by refinement direction.
        //  - LOCAL coarser (localNeedsRefinement()): the local partition must subdivide its own element. Enqueue the
        //    localKey for the downstream local-refinement step (m27q/B10c) — do NOT ask a remote partition.
        //  - GHOST coarser (!localNeedsRefinement()): the ghost-owning partition is the coarse side that must refine,
        //    so a remote request to its sourceRank is warranted. Only these reach the wire.
        var remoteViolations = new ArrayList<BalanceViolation<Key>>(violations.size());
        for (var v : violations) {
            if (v.localNeedsRefinement()) {
                localRefinementQueue.add(v.localKey());
            } else {
                remoteViolations.add(v);
            }
        }

        var byRank = remoteViolations.stream().collect(Collectors.groupingBy(BalanceViolation::sourceRank));

        var requests = new ArrayList<RefinementRequest<Key>>(byRank.size());
        for (var group : byRank.values()) {
            int treeLevel = 0;
            var boundaryKeys = new ArrayList<Key>(group.size() * 2);
            for (var v : group) {
                treeLevel = Math.max(treeLevel, Math.max(v.localLevel(), v.ghostLevel()));
                boundaryKeys.add(v.localKey());
                boundaryKeys.add(v.ghostKey());
            }
            requests.add(new RefinementRequest<>(localRank, 0L, 0, treeLevel, boundaryKeys, timestamp));
        }
        return requests;
    }

    /**
     * Drain the local refinement queue (Luciferase-uhsn, B10b — D3).
     *
     * <p>Returns and removes all localKeys queued by {@link #createRefinementRequests} for violations where the local
     * element is the coarser side ({@link BalanceViolation#localNeedsRefinement()}). These elements must be subdivided
     * locally rather than via a remote request. Consumed by the downstream local-refinement step (m27q/B10c). After
     * this call the queue is empty.
     *
     * @return the queued local refinement keys (empty if none); insertion order is not guaranteed
     */
    public List<Key> drainLocalRefinements() {
        // Iterate-and-remove in one pass so a key added concurrently between a snapshot and a bulk remove cannot be
        // silently dropped (it is either returned here or remains for the next drain). The newKeySet() iterator is
        // weakly consistent and supports remove().
        var drained = new ArrayList<Key>(localRefinementQueue.size());
        for (var it = localRefinementQueue.iterator(); it.hasNext(); ) {
            drained.add(it.next());
            it.remove();
        }
        return drained;
    }
}
