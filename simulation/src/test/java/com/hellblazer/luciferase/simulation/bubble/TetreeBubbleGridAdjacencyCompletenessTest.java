/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.topology.SplitPlane;
import com.hellblazer.luciferase.simulation.topology.SplitProposal;
import com.hellblazer.luciferase.simulation.topology.TopologyExecutor;
import com.hellblazer.luciferase.simulation.topology.TopologyMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-nasdz: {@link TetreeBubbleGrid#resolveAdjacentLeafKeys} must return exactly the registered leaves
 * whose closed tetrahedron touches the query leaf's (distance zero: at least a shared vertex), on a uniform
 * grid and on grids refined through real {@link TopologyExecutor} splits, and the relation must be symmetric.
 * <p>
 * The oracle is brute force over the registered leaves and independent of the grid and detector code: two
 * closed tetrahedra touch iff no separating axis strictly separates them (face normals of both and every
 * edge-edge cross product), in exact integer arithmetic on {@link Tet#coordinates()}. It handles leaves of
 * different levels, which a common-lattice-vertex test would not.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetreeBubbleGridAdjacencyCompletenessTest {

    private static final WorldBounds WORLD = new WorldBounds(0f, 100f);
    private static final long[]      SEEDS = { 11L, 4242L, 20261219L };
    private static final TestClock   CLOCK = new TestClock(1_000L);

    // ------------------------------------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------------------------------------

    @Test
    void uniform48CellGrid_matchesBruteForceAndIsSymmetric() {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(1, WORLD, 10L);
        assertEquals(48, grid.getBubbleCount(), "a world of 100 gives 48 cells");
        assertEquals(15, grid.getBaseLevel(), "a world of 100 is partitioned at level 15 (cube edge 64)");

        var stats = assertCompleteAndSymmetric(grid);
        assertEquals(48, stats.leaves);
        assertTrue(stats.touchingPairs > 1000, "the oracle must find many touching pairs, got " + stats.touchingPairs);
    }

    @Test
    void oneLevelOfRefinement_matchesBruteForceAndIsSymmetric() {
        for (long seed : SEEDS) {
            var fixture = new Refined(seed);
            fixture.splitRandomLeaves(5);
            assertEquals(48 - 5 + 5 * 8, fixture.grid.getBubbleCount());
            assertEquals(2, levelsPresent(fixture.grid).size(), "one refinement gives two levels");

            var stats = assertCompleteAndSymmetric(fixture.grid);
            assertTrue(stats.crossLevelPairs > 20, "seed " + seed + ": need cross-level pairs, got " + stats.crossLevelPairs);
        }
    }

    @Test
    void twoLevelsOfRefinement_matchesBruteForceAndIsSymmetric() {
        for (long seed : SEEDS) {
            var fixture = new Refined(seed);
            fixture.splitRandomLeaves(5);
            fixture.splitRandomLeavesAtDeepestLevel(3);
            assertEquals(3, levelsPresent(fixture.grid).size(), "two refinements give three levels");

            var stats = assertCompleteAndSymmetric(fixture.grid);
            assertTrue(stats.crossLevelPairs > 20, "seed " + seed + ": need cross-level pairs, got " + stats.crossLevelPairs);
        }
    }

    /** An interior leaf of a 384-cell grid touches about 70 leaves; the returned set has to be all of them. */
    @Test
    void interiorLeaf_reachesTheFullTouchingSet() {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(8, WORLD, 10L);
        assertEquals(384, grid.getBubbleCount());

        var leaves = sortedLeaves(grid);
        int best = -1;
        TetreeKey<?> bestKey = null;
        Set<TetreeKey<?>> bestExpected = null;
        for (var key : leaves.keySet()) {
            var expected = touching(leaves, key);
            if (expected.size() > best) {
                best = expected.size();
                bestKey = key;
                bestExpected = expected;
            }
        }
        assertTrue(best >= 60, "a 384-cell grid has leaves touching about 70 others, got " + best);
        assertEquals(bestExpected, grid.resolveAdjacentLeafKeys(bestKey),
                     "the best-connected leaf must return its whole touching set (" + best + ")");
    }

    /**
     * One leaf refined k levels deeper than the rest (a chain of Bey replacements, an antichain throughout):
     * the answer stays exact, and the finer step looks at exactly the registered leaves deeper than the queried
     * one, not at anything that grows with the level gap. No clock is involved.
     */
    @Test
    void deepRefinementElsewhere_staysExactAndWorkIsBoundedByRegisteredLeaves() {
        for (int k : new int[] { 0, 2, 4, 6 }) {
            var grid = new TetreeBubbleGrid((byte) 21);
            grid.createBubbles(1, WORLD, 10L);
            byte base = grid.getBaseLevel();
            var cur = sortedLeaves(grid).keySet().iterator().next();
            for (int i = 0; i < k; i++) {
                var tet = Tet.tetrahedron(cur);
                grid.removeBubble(grid.getBubble(cur).id());
                var children = tet.geometricSubdivide();
                for (var c : children) {
                    grid.addBubble(new EnhancedBubble(UUID.randomUUID(), (byte) (base + i + 1), 10L), c.tmIndex());
                }
                cur = children[0].tmIndex();
            }
            assertEquals(base + k, grid.getMaxLeafLevel(), "the deep chain is registered");

            var leaves = sortedLeaves(grid);
            int worst = 0;
            for (var key : leaves.keySet()) {
                int[] examined = { -1 };
                var actual = grid.resolveAdjacentLeafKeys(key, n -> examined[0] = n);
                assertEquals(touching(leaves, key), actual, "k=" + k + " " + key);
                long deeper = leaves.keySet().stream().filter(o -> o.getLevel() > key.getLevel()).count();
                assertEquals(deeper, examined[0], "k=" + k + ": candidates examined must be the deeper registered leaves");
                worst = Math.max(worst, examined[0]);
            }
            assertTrue(worst <= 8 * Math.max(k, 1), "k=" + k + ": at most the chain's leaves, got " + worst);
        }
    }

    /**
     * A legacy {@code createBubbles(count, maxLevel)} grid registers ancestors and descendants together (not an
     * antichain), where the touching-set contract is documented as not guaranteed. What is pinned: a leaf is
     * never adjacent to itself or to its own registered descendants, and every returned key is registered.
     */
    @Test
    void legacyNonAntichainGrid_neverReturnsTheLeafOrItsOwnDescendants() {
        var grid = new TetreeBubbleGrid((byte) 5);
        grid.createBubbles(16, (byte) 2, 16L);
        var keys = sortedLeaves(grid).keySet();
        assertTrue(levelsPresent(grid).size() > 1, "the legacy grid must register several levels");
        int examined = 0;
        for (var key : keys) {
            for (var adjacent : grid.resolveAdjacentLeafKeys(key)) {
                examined++;
                assertTrue(grid.containsBubble(adjacent), "returned keys are registered");
                assertTrue(!adjacent.equals(key), "never itself");
                var anc = Tet.tetrahedron(adjacent);
                while (anc.l() > key.getLevel()) {
                    anc = anc.parent();
                }
                assertTrue(adjacent.getLevel() <= key.getLevel() || !anc.tmIndex().equals(key),
                           key + " must not be adjacent to its own descendant " + adjacent);
            }
        }
        assertTrue(examined > 0, "some adjacency must be returned, else the check is vacuous");
    }

    // ------------------------------------------------------------------------------------------------
    // Fixture: a partition grid refined through the public TopologyExecutor
    // ------------------------------------------------------------------------------------------------

    private static final class Refined {
        final TetreeBubbleGrid grid = new TetreeBubbleGrid((byte) 21);
        final EntityAccountant accountant = new EntityAccountant();
        final TopologyExecutor executor;
        final Random           random;

        Refined(long seed) {
            grid.createBubbles(1, WORLD, 10L);
            executor = new TopologyExecutor(grid, accountant, new TopologyMetrics());
            executor.setClock(CLOCK);
            random = new Random(seed);
        }

        void splitRandomLeaves(int count) {
            split(new ArrayList<>(sortedLeaves(grid).keySet()), count);
        }

        void splitRandomLeavesAtDeepestLevel(int count) {
            int deepest = levelsPresent(grid).stream().mapToInt(Integer::intValue).max().orElseThrow();
            var deepKeys = new ArrayList<TetreeKey<?>>();
            for (var key : sortedLeaves(grid).keySet()) {
                if (key.getLevel() == deepest) {
                    deepKeys.add(key);
                }
            }
            split(deepKeys, count);
        }

        private void split(List<TetreeKey<?>> candidates, int count) {
            java.util.Collections.shuffle(candidates, random);
            for (var key : candidates.subList(0, count)) {
                var bubble = grid.getBubble(key);
                // An empty bubble aborts the split (ALL_CHILDREN_EMPTY): give it one entity at its centroid.
                var tet = Tet.tetrahedron(key);
                var v = tet.coordinates();
                var at = new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f, (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                                     (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
                var entity = UUID.nameUUIDFromBytes(("e" + key).getBytes());
                bubble.addEntity(entity.toString(), at, null);
                accountant.register(bubble.id(), entity);

                var plane = new SplitPlane(new Point3f(1f, 0f, 0f), v[0].x);
                var result = executor.execute(new SplitProposal(UUID.randomUUID(), bubble.id(), plane,
                                                                DigestAlgorithm.DEFAULT.getOrigin(),
                                                                CLOCK.currentTimeMillis()));
                assertTrue(result.success(), "split of " + key + " must succeed: " + result.message());
            }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Assertions
    // ------------------------------------------------------------------------------------------------

    private record Stats(int leaves, int touchingPairs, int crossLevelPairs) {
    }

    private static Stats assertCompleteAndSymmetric(TetreeBubbleGrid grid) {
        var leaves = sortedLeaves(grid);
        var returned = new HashMap<TetreeKey<?>, Set<TetreeKey<?>>>();
        int touchingPairs = 0, crossLevel = 0, missing = 0, extra = 0;
        var failures = new ArrayList<String>();
        for (var key : leaves.keySet()) {
            var expected = touching(leaves, key);
            var actual = grid.resolveAdjacentLeafKeys(key);
            returned.put(key, actual);
            touchingPairs += expected.size();
            for (var e : expected) {
                if (e.getLevel() != key.getLevel()) {
                    crossLevel++;
                }
            }
            var miss = new HashSet<>(expected);
            miss.removeAll(actual);
            var extr = new HashSet<>(actual);
            extr.removeAll(expected);
            missing += miss.size();
            extra += extr.size();
            if (!miss.isEmpty() || !extr.isEmpty()) {
                failures.add("L" + key.getLevel() + " " + key + ": expected " + expected.size() + " missing " + miss.size()
                             + " extra " + extr.size());
            }
        }
        int asymmetric = 0;
        for (var entry : returned.entrySet()) {
            for (var other : entry.getValue()) {
                if (!returned.get(other).contains(entry.getKey())) {
                    asymmetric++;
                }
            }
        }
        assertEquals(0, failures.size(),
                     leaves.size() + " leaves, " + touchingPairs + " touching ordered pairs, " + missing + " missing, " + extra
                     + " extra, " + asymmetric + " asymmetric; first: " + failures.subList(0, Math.min(3, failures.size())));
        assertEquals(0, asymmetric, "the relation must be symmetric");
        return new Stats(leaves.size(), touchingPairs, crossLevel);
    }

    private static Set<Integer> levelsPresent(TetreeBubbleGrid grid) {
        var levels = new HashSet<Integer>();
        for (var key : grid.getBubblesWithKeys().keySet()) {
            levels.add((int) key.getLevel());
        }
        return levels;
    }

    /** Registered leaves in a deterministic order, with their tetrahedra decoded once. */
    private static Map<TetreeKey<?>, Point3i[]> sortedLeaves(TetreeBubbleGrid grid) {
        var keys = new ArrayList<>(grid.getBubblesWithKeys().keySet());
        keys.sort(Comparator.comparing((TetreeKey<?> k) -> (int) k.getLevel()).thenComparing(Object::toString));
        var out = new java.util.LinkedHashMap<TetreeKey<?>, Point3i[]>();
        for (var key : keys) {
            out.put(key, Tet.tetrahedron(key).coordinates());
        }
        return out;
    }

    /** Oracle: every OTHER registered leaf whose closed tetrahedron touches this one's. */
    private static Set<TetreeKey<?>> touching(Map<TetreeKey<?>, Point3i[]> leaves, TetreeKey<?> key) {
        var mine = leaves.get(key);
        var out = new HashSet<TetreeKey<?>>();
        for (var other : leaves.entrySet()) {
            if (!other.getKey().equals(key) && touches(mine, other.getValue())) {
                out.add(other.getKey());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------
    // Closed tetrahedra intersect iff no separating axis strictly separates them.
    // ------------------------------------------------------------------------------------------------

    static boolean touches(Point3i[] a, Point3i[] b) {
        long ox = a[0].x, oy = a[0].y, oz = a[0].z;
        long[][] pa = rel(a, ox, oy, oz), pb = rel(b, ox, oy, oz);
        var axes = new ArrayList<long[]>();
        addFaceNormals(pa, axes);
        addFaceNormals(pb, axes);
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                var ea = sub(pa[j], pa[i]);
                for (int k = 0; k < 4; k++) {
                    for (int l = k + 1; l < 4; l++) {
                        axes.add(cross(ea, sub(pb[l], pb[k])));
                    }
                }
            }
        }
        for (var axis : axes) {
            if (axis[0] == 0 && axis[1] == 0 && axis[2] == 0) {
                continue; // parallel edges give no axis
            }
            long minA = Long.MAX_VALUE, maxA = Long.MIN_VALUE, minB = Long.MAX_VALUE, maxB = Long.MIN_VALUE;
            for (var p : pa) {
                long d = dot(axis, p);
                minA = Math.min(minA, d);
                maxA = Math.max(maxA, d);
            }
            for (var p : pb) {
                long d = dot(axis, p);
                minB = Math.min(minB, d);
                maxB = Math.max(maxB, d);
            }
            if (maxA < minB || maxB < minA) {
                return false; // strictly separated
            }
        }
        return true;
    }

    private static long[][] rel(Point3i[] v, long ox, long oy, long oz) {
        var r = new long[4][];
        for (int i = 0; i < 4; i++) {
            r[i] = new long[] { v[i].x - ox, v[i].y - oy, v[i].z - oz };
        }
        return r;
    }

    private static void addFaceNormals(long[][] p, List<long[]> axes) {
        for (int skip = 0; skip < 4; skip++) {
            var f = new ArrayList<long[]>();
            for (int i = 0; i < 4; i++) {
                if (i != skip) {
                    f.add(p[i]);
                }
            }
            axes.add(cross(sub(f.get(1), f.get(0)), sub(f.get(2), f.get(0))));
        }
    }

    private static long[] sub(long[] a, long[] b) {
        return new long[] { a[0] - b[0], a[1] - b[1], a[2] - b[2] };
    }

    private static long[] cross(long[] a, long[] b) {
        return new long[] { Math.subtractExact(Math.multiplyExact(a[1], b[2]), Math.multiplyExact(a[2], b[1])),
                            Math.subtractExact(Math.multiplyExact(a[2], b[0]), Math.multiplyExact(a[0], b[2])),
                            Math.subtractExact(Math.multiplyExact(a[0], b[1]), Math.multiplyExact(a[1], b[0])) };
    }

    private static long dot(long[] a, long[] b) {
        return Math.addExact(Math.addExact(Math.multiplyExact(a[0], b[0]), Math.multiplyExact(a[1], b[1])),
                             Math.multiplyExact(a[2], b[2]));
    }
}
