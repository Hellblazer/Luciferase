// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.CubicBounds;
import com.hellblazer.luciferase.lucien.forest.DynamicForestManager;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestEntityManager;
import com.hellblazer.luciferase.lucien.forest.ForestLoadBalancer;
import com.hellblazer.luciferase.lucien.forest.TreeMetadata;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A box is spanned over cells only where it has at most {@link Constants#MAX_SPANNING_CELLS} of them at the level to
 * be used, inside the domain or past it. Over that it is held in one node, and the queries that go by boxes look at it
 * directly. The boxes here lie inside the domain and have some 10^16 cells at {@link #LEVEL}: a path that enumerated
 * them would run out of time or heap, and a path that completes is asserted by the number of nodes it files in.
 * <p>
 * Below that limit a box is spanned at the level asked for only where it has at most the spanning policy's
 * {@link EntitySpanningPolicy#getMaxSpanNodes()} cells there; past it, it is filed in the cells of a coarser level.
 */
@Timeout(60)
class SpanningCapTest {
    /** Unit cells. */
    private static final byte         LEVEL = 21;
    private static final LongEntityID ID    = new LongEntityID(1_000);
    private static final LongEntityID OTHER = new LongEntityID(1_001);
    private static final Point3f      AT    = new Point3f(1_000_001, 1_000_003, 1_000_007);

    enum Kind {
        OCTREE(200), SFC(200), TETREE(112), PYRAMID(200);

        /**
         * The box's side in units of 1024, chosen so that the cells of level 9, 4096 wide, are under the cap and those
         * of level 10 over it; a tetree has six tetrahedra to a cube.
         */
        final int side;

        Kind(int side) {
            this.side = side;
        }

        @SuppressWarnings("unchecked")
        <K extends SpatialKey<K>> AbstractSpatialIndex<K, LongEntityID, String> index() {
            return index(EntitySpanningPolicy.withSpanning());
        }

        <K extends SpatialKey<K>> AbstractSpatialIndex<K, LongEntityID, String> index(EntitySpanningPolicy policy) {
            return index(new SequentialLongIDGenerator(), policy);
        }

        @SuppressWarnings("unchecked")
        <K extends SpatialKey<K>, I extends EntityID> AbstractSpatialIndex<K, I, String> index(
        EntityIDGenerator<I> ids, EntitySpanningPolicy policy) {
            return (AbstractSpatialIndex<K, I, String>) switch (this) {
                case OCTREE -> new Octree<I, String>(ids, 4, (byte) 21, policy);
                case SFC -> new SFCArrayIndex<I, String>(ids, 4, (byte) 21, policy);
                case TETREE -> new Tetree<I, String>(ids, 4, (byte) 21, policy);
                case PYRAMID -> new PyramidIndex<I, String>(ids, 4, (byte) 21, policy);
            };
        }

        EntityBounds box() {
            return new EntityBounds(AT, side * 512f);
        }

        /** A small cube in a corner of the box, far from its position. */
        Spatial.Cube corner() {
            var box = box();
            return new Spatial.Cube(box.getMinX() + 10, box.getMinY() + 10, box.getMinZ() + 10, 5);
        }

        Point3f inCorner() {
            var box = box();
            return new Point3f(box.getMinX() + 12, box.getMinY() + 12, box.getMinZ() + 12);
        }
    }

    /**
     * Entities either side of a point at every scale, and then one across the domain, so that the split of the root
     * cascades down around the point.
     */
    private static void splitAround(AbstractSpatialIndex<?, LongEntityID, String> tree, Point3f at) {
        long next = 1;
        for (int i = 0; i < 20; i++) {
            for (var sign : new int[] { 1, -1 }) {
                var offset = sign * (1 << i);
                for (var near : List.of(new Point3f(at.x + offset, at.y, at.z), new Point3f(at.x, at.y + offset, at.z),
                                        new Point3f(at.x, at.y, at.z + offset))) {
                    if (near.x >= 0 && near.y >= 0 && near.z >= 0 && near.x < 1 << 21 && near.y < 1 << 21
                    && near.z < 1 << 21) {
                        tree.insert(new LongEntityID(next++), near, (byte) 0, "near");
                    }
                }
            }
        }
        tree.insert(new LongEntityID(next), new Point3f(2_000_000, 2_000_000, 2_000_000), (byte) 0, "across");
    }

    private static List<Integer> levels(AbstractSpatialIndex<?, LongEntityID, String> tree, LongEntityID id) {
        return tree.getEntityLocations(id).stream().map(key -> (int) key.getLevel()).sorted().toList();
    }

    /** One node, and no more than a second for its position where the tree is split below the level asked for. */
    private static void assertOneNode(AbstractSpatialIndex<?, LongEntityID, String> tree, LongEntityID id) {
        var nodes = tree.getEntitySpanCount(id);
        assertTrue(nodes == 1 || nodes == 2, () -> nodes + " nodes, at levels " + levels(tree, id));
    }

    /** The coarsest level the entity is held at. */
    private static byte heldAt(AbstractSpatialIndex<?, LongEntityID, String> tree, LongEntityID id) {
        return (byte) tree.getEntityLocations(id).stream().mapToInt(key -> key.getLevel()).min().orElseThrow();
    }

    /** By its box far from its position, and by its position, for a box filed at the level it was spanned at. */
    private static void assertFound(AbstractSpatialIndex<?, LongEntityID, String> tree, Kind kind, LongEntityID id) {
        // A PyramidIndex key of that level can be a tet of a shallower one, so its cells do not name it
        assertFound(tree, kind, id,
                    kind == Kind.PYRAMID ? tree.getEntityManager().getSpanLevel(id) : heldAt(tree, id));
    }

    private static void assertFound(AbstractSpatialIndex<?, LongEntityID, String> tree, Kind kind, LongEntityID id,
                                    byte filedAt) {
        var cube = kind.corner();
        if (!tree.containsEntity(OTHER)) {
            // At the finest level: a tetree's one cell at level 0 does not hold every point of the domain
            tree.insert(OTHER, kind.inCorner(), (byte) 21, "other");
        }
        assertTrue(tree.entitiesInRegion(cube).contains(id), "entitiesInRegion");
        assertTrue(tree.findCollisionsInRegion(cube)
                       .stream()
                       .anyMatch(pair -> id.equals(pair.entityId1()) || id.equals(pair.entityId2())),
                   "findCollisionsInRegion");
        assertTrue(tree.planeIntersectAll(Plane3D.parallelToYZ(kind.inCorner().x))
                       .stream()
                       .anyMatch(met -> id.equals(met.entityId())), "planeIntersectAll");
        // Where no walk from the root reaches it, a lookup finds it at the level it is held at
        var level = tree.isReachedFromRoot(id) ? tree.levelFromRoot(AT, (byte) 21)
                                               : tree.getEntityLocations(id).iterator().next().getLevel();
        assertTrue(tree.lookup(AT, level).contains(id),
                   "lookup at its position, level " + level + ", held " + tree.getEntityLocations(id));
        assertTrue(tree.lookup(kind.inCorner(), filedAt).contains(id),
                   "lookup at a point of its box, level " + filedAt + ", held " + tree.getEntityLocations(id));
        assertTrue(tree.kNearestNeighbors(AT, 1, Float.MAX_VALUE).contains(id), "nearest neighbours");
        assertFoundByTheOtherQueries(tree, kind, id);
    }

    /** The queries by box that the region, the plane and the lookup above leave out. */
    private static void assertFoundByTheOtherQueries(AbstractSpatialIndex<?, LongEntityID, String> tree, Kind kind,
                                                     LongEntityID id) {
        var at = kind.inCorner();
        var box = kind.box();
        var crossing = Plane3D.parallelToYZ(at.x);
        assertTrue(tree.findCollisions(OTHER).stream().anyMatch(pair -> pair.involves(id)), "findCollisions");
        assertTrue(tree.findAllCollisions().stream().anyMatch(pair -> pair.involves(id) && pair.involves(OTHER)),
                   "findAllCollisions");
        assertTrue(tree.planeIntersectWithinDistance(crossing, 1)
                       .stream()
                       .anyMatch(met -> id.equals(met.entityId())), "planeIntersectWithinDistance");
        assertTrue(tree.planeIntersectPositiveSide(Plane3D.parallelToYZ(box.getMinX() - 1_000))
                       .stream()
                       .anyMatch(met -> id.equals(met.entityId())), "planeIntersectPositiveSide");
        assertTrue(tree.planeIntersectNegativeSide(Plane3D.parallelToYZ(box.getMaxX() + 1_000))
                       .stream()
                       .anyMatch(met -> id.equals(met.entityId())), "planeIntersectNegativeSide");
        // Upwards from below the box, so that the box is nearer than the other entity inside it
        var ray = new Ray3D(new Point3f(at.x, at.y, box.getMinZ() - 100), new Vector3f(0, 0, 1));
        assertTrue(tree.rayIntersectAll(ray).stream().anyMatch(hit -> id.equals(hit.entityId())), "rayIntersectAll");
        assertTrue(tree.rayIntersectFirst(ray).map(hit -> id.equals(hit.entityId())).orElse(false),
                   "rayIntersectFirst");
        assertTrue(tree.rayIntersectWithin(ray, 1_000).stream().anyMatch(hit -> id.equals(hit.entityId())),
                   "rayIntersectWithin");
        var camera = new Point3f(at.x, at.y, at.z + 500);
        var frustum = Frustum3D.createOrthographic(camera, at, new Vector3f(0, 1, 0), at.x - 5, at.x + 5, at.y - 5,
                                                   at.y + 5, 1, 1_000);
        assertTrue(tree.frustumCullVisible(frustum, camera).stream().anyMatch(seen -> id.equals(seen.entityId())),
                   "frustumCullVisible with a camera");
        assertTrue(tree.frustumCullIntersecting(frustum, camera).stream().anyMatch(seen -> id.equals(seen.entityId())),
                   "frustumCullIntersecting");
    }

    private static PyramidIndex<LongEntityID, String> pyramid() {
        return new PyramidIndex<>(new SequentialLongIDGenerator(), 4, (byte) 21, EntitySpanningPolicy.withSpanning());
    }

    /** The count of cube cells of the whole domain at the finest level is 2^63, more than a long holds. */
    @Test
    void aPyramidCountsTheWholeDomainBeforeItEnumeratesACell() {
        var index = pyramid();
        var reads = new AtomicInteger();
        var far = (float) Constants.MAX_COORD;
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f(far, far, far)) {
            @Override
            public float getMaxX() {
                reads.incrementAndGet();
                return super.getMaxX();
            }
        };

        index.insert(ID, AT, (byte) 21, "a", box);

        assertOneNode(index, ID);
        // A descent reads the box once for every cell it visits
        assertTrue(reads.get() < 100, () -> "cells were enumerated: the box was read " + reads.get() + " times");
    }

    /** A corner past 2^31 overflows an int counted in whole cells. */
    @Test
    void aPyramidBoxReachingPastTheIntRangeIsFoundByItsBox() {
        var index = pyramid();
        var box = new EntityBounds(new Point3f(AT.x - 500, AT.y - 500, AT.z - 500), new Point3f(3e9f, 3e9f, 3e9f));

        index.insert(ID, AT, (byte) 11, "a", box);

        assertOneNode(index, ID);
        var at = new Point3f(2_000_000, 2_000_000, 2_000_000);
        assertFoundAway(index, at);
        assertTrue(index.planeIntersectAll(Plane3D.parallelToYZ(at.x))
                        .stream()
                        .anyMatch(met -> ID.equals(met.entityId())), "planeIntersectAll");
    }

    @Test
    void aPyramidSpansABoxUnderTheCapThatReachesPastTheIntRange() {
        var index = pyramid();
        var box = new EntityBounds(new Point3f(AT.x - 500, AT.y - 500, AT.z - 500),
                                   new Point3f(3e9f, AT.y + 500, AT.z + 500));

        index.insert(ID, AT, (byte) 11, "a", box);

        assertTrue(index.getEntitySpanCount(ID) > 1, "spanned over " + index.getEntitySpanCount(ID));
        assertFoundAway(index, new Point3f(2_000_000, AT.y, AT.z));
    }

    /**
     * By region and collision at a point of the box away from the entity's position. A spanned box of a pyramid index
     * has no cells in the part of the cube its two roots leave out, so a plane there misses it, past the domain or not.
     */
    private static void assertFoundAway(AbstractSpatialIndex<?, LongEntityID, String> tree, Point3f at) {
        var cube = new Spatial.Cube(at.x - 2, at.y - 2, at.z - 2, 5);
        assertTrue(tree.entitiesInRegion(cube).contains(ID), "entitiesInRegion");
        tree.insert(OTHER, at, (byte) 21, "other");
        assertTrue(tree.findCollisionsInRegion(cube).stream().anyMatch(pair -> pair.involves(ID)),
                   "findCollisionsInRegion");
    }

    /**
     * The two root pyramids hold the points whose z is the least or the greatest of the three; where z lies between x
     * and y there is no cell. A thin box from {@link #AT} along x runs through such a part.
     */
    @Test
    void aSpannedPyramidBoxIsFoundWhereNeitherRootHasACell() {
        var index = pyramid();
        var spanAt = (byte) 11;
        var box = new EntityBounds(new Point3f(AT.x - 500, AT.y - 500, AT.z - 500),
                                   new Point3f(1_200_000, AT.y + 500, AT.z + 500));
        index.insert(ID, AT, spanAt, "a", box);
        assertTrue(index.getEntitySpanCount(ID) > 1, "fixture: spanned");
        var at = new Point3f(1_100_000, AT.y, AT.z);

        assertFoundThere(index, at, spanAt, "as inserted");
        var shifted = new Point3f(AT.x, AT.y, AT.z + 100);
        index.updateEntity(ID, shifted, spanAt);
        assertEquals(spanAt, index.getEntityManager().getSpanLevel(ID), "spanned at the level asked for");
        assertFoundThere(index, new Point3f(at.x, at.y, at.z + 100), spanAt, "as updated");

        var copy = pyramid();
        copy.insertAsHeld(ID, shifted, spanAt, index.getEntityManager().getSpanLevel(ID), "a",
                          index.getEntityBounds(ID));
        assertFoundThere(copy, new Point3f(at.x, at.y, at.z + 100), spanAt, "as copied");

        index.removeEntity(ID);
        assertFalse(index.lookup(new Point3f(at.x, at.y, at.z + 100), spanAt).contains(ID), "removed");
    }

    private static <K extends SpatialKey<K>> void assertFoundThere(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                                   Point3f point, byte level, String what) {
        assertTrue(index.lookup(point, level).contains(ID), "lookup, " + what);
        assertTrue(index.planeIntersectAll(Plane3D.parallelToYZ(point.x))
                        .stream()
                        .anyMatch(met -> ID.equals(met.entityId())), "planeIntersectAll, " + what);
    }

    /**
     * A box that reaches between the roots in one order of x and y only, and a point of it there: no cell of the box is
     * at that point, so a lookup finds it by its bounds, at the level it was filed at and at any other whose key there
     * is the same.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aPyramidBoxBetweenTheRootsIsFoundByItsBox(boolean mirrored) {
        var index = pyramid();
        AbstractSpatialIndex<PyramidKey, LongEntityID, String> keys = index;
        var filed = (byte) 10;
        var box = new EntityBounds(xy(-2_871, 990_158, -5_089, mirrored), xy(2_427, 993_794, 5_825, mirrored));
        index.insert(ID, xy(0, 991_976, 368, mirrored), filed, "a", box);
        var point = xy(776, 993_644.75f, 5_825, mirrored);
        assertEquals(keys.calculateSpatialIndex(point, filed), keys.calculateSpatialIndex(point, (byte) 15),
                     "fixture: one element at both levels");

        assertTrue(index.lookup(point, filed).contains(ID), "the level filed at");
        assertTrue(index.lookup(point, (byte) 15).contains(ID), "a level with the same element");
    }

    /** The point, with x and y exchanged when {@code mirrored}. */
    private static Point3f xy(float x, float y, float z, boolean mirrored) {
        return mirrored ? new Point3f(y, x, z) : new Point3f(x, y, z);
    }

    /** A box clear of that part is in its cells and is not checked one by one. */
    @Test
    void aPyramidBoxClearOfThatPartStaysInItsCells() {
        var index = pyramid();
        var at = new Point3f(1_000_000, 1_000_000, 5_000);
        index.insert(ID, at, (byte) 11, "a", new EntityBounds(at, 3_000));

        assertTrue(index.getEntitySpanCount(ID) > 1, "fixture: spanned");
        assertFalse(index.getEntityManager().entitiesAwayFromNodes().contains(ID));
    }

    /** The default policy does not span, and a plane that misses the box's one node still returns it: it goes by boxes. */
    @ParameterizedTest
    @EnumSource
    void aPlaneThatMissesTheNodeOfAnUnspannedBoxStillReturnsIt(Kind kind) {
        var index = kind.index(new EntitySpanningPolicy());
        index.insert(ID, AT, LEVEL, "a", new EntityBounds(AT, 100_000));

        assertTrue(index.planeIntersectAll(Plane3D.parallelToYZ(AT.x + 0.5f))
                        .stream()
                        .anyMatch(met -> ID.equals(met.entityId())), "through its node");
        assertTrue(index.planeIntersectAll(Plane3D.parallelToYZ(AT.x + 50_000))
                        .stream()
                        .anyMatch(met -> ID.equals(met.entityId())), "through the box alone");
        assertFalse(index.planeIntersectAll(Plane3D.parallelToYZ(AT.x + 100_001))
                         .stream()
                         .anyMatch(met -> ID.equals(met.entityId())), "clear of the box");
    }

    /** Held at a level deeper than the one recorded: the policy decides at the level asked for. */
    @Test
    void anInsertAsHeldDeeperThanTheSpanLevelRecordsTheLevelItSpansAt() {
        var spanning = Kind.OCTREE.<MortonKey>index();
        spanning.insertAsHeld(ID, AT, LEVEL, (byte) 8, "a", new EntityBounds(AT, 40));
        assertEquals(LEVEL, spanning.getEntityManager().getSpanLevel(ID));
        assertTrue(spanning.getEntitySpanCount(ID) > 1, "spanned");

        var single = Kind.OCTREE.<MortonKey>index(new EntitySpanningPolicy());
        single.insertAsHeld(ID, AT, LEVEL, (byte) 8, "a", new EntityBounds(AT, 40));
        assertEquals(8, single.getEntityManager().getSpanLevel(ID));
        assertEquals(1, single.getEntitySpanCount(ID), "not spanned");
    }

    /** No cell is met, so nothing is over the cap; the loops over the two other axes must not run for that. */
    @ParameterizedTest
    @EnumSource
    void aBoxThatMeetsNoCellOfOneAxisIsFiledAtItsPosition(Kind kind) {
        var index = kind.index();
        var box = new EntityBounds(new Point3f(0, 0, 3e6f), new Point3f(Constants.MAX_COORD, Constants.MAX_COORD,
                                                                         3e6f + 10));

        index.insert(ID, AT, (byte) 21, "a", box);

        assertOneNode(index, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aBoxOverTheCapInsideTheDomainIsFiledInOneNode(Kind kind) {
        insertAndUpdate(kind);
    }

    private static <K extends SpatialKey<K>> void insertAndUpdate(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();

        index.insert(ID, AT, LEVEL, "a", kind.box());

        assertOneNode(index, ID);
        assertFound(index, kind, ID);
        index.updateEntity(ID, AT, LEVEL);
        assertOneNode(index, ID);
        assertFound(index, kind, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aBatchFilesABoxOverTheCapInOneNode(Kind kind) {
        batch(kind);
    }

    private static <K extends SpatialKey<K>> void batch(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();

        var id = index.insertBatchWithSpanning(List.of(kind.box()), List.of("a"), LEVEL).get(0);

        assertOneNode(index, id);
        assertFound(index, kind, id);
    }

    @ParameterizedTest
    @EnumSource
    void aLookupAtAPointOfABoxOverTheCapReturnsIt(Kind kind) {
        lookupByBounds(kind);
    }

    private static <K extends SpatialKey<K>> void lookupByBounds(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();
        var box = kind.box();
        index.insert(ID, AT, LEVEL, "a", box);
        var corner = kind.inCorner();

        assertTrue(index.lookup(corner, LEVEL).contains(ID), "a point of the box");
        assertFalse(index.lookup(new Point3f(box.getMaxX() + 1, AT.y, AT.z), LEVEL).contains(ID), "just outside");
        assertFalse(index.lookup(new Point3f(AT.x, AT.y, box.getMinZ() - 1), LEVEL).contains(ID), "just below");
        // As for any entity in an unsplit tree: a level coarser than it is held at names a cell that does not exist
        assertFalse(index.lookup(corner, (byte) 5).contains(ID), "a coarser level");

        index.updateEntity(ID, new Point3f(AT.x + 5_000, AT.y, AT.z), LEVEL);
        assertEquals(LEVEL, index.getEntityManager().getSpanLevel(ID), "filed at the level asked for");
        assertFalse(index.lookup(corner, LEVEL).contains(ID), "the box has moved off the point");
        assertTrue(index.lookup(new Point3f(box.getMaxX() + 4_000, AT.y, AT.z), LEVEL).contains(ID), "and onto it");

        index.removeEntity(ID);
        assertFalse(index.lookup(new Point3f(box.getMaxX() + 4_000, AT.y, AT.z), LEVEL).contains(ID), "removed");
    }

    /**
     * At each level a box over the cap answers as a box in its cells does: both are held at level 10, one under the cap
     * and one over it.
     */
    @ParameterizedTest
    @EnumSource
    void aBoxOverTheCapAnswersALookupAtTheLevelsASpannedOneDoes(Kind kind) {
        levelsOfALookup(kind);
    }

    private static <K extends SpatialKey<K>> void levelsOfALookup(Kind kind) {
        var heldAt = (byte) 10;
        // Where z is the greatest of the three by far, so that no part of either box is between the pyramid roots
        var at = new Point3f(500_001, 600_003, 1_500_007);
        var point = new Point3f(at.x + 30_000, at.y + 10_000, at.z + 40_000);
        // The box under the limit is spanned at the level asked for, more cells than the default policy gives one entity
        var under = kind.<K>index(everyCell());
        under.insert(ID, at, heldAt, "a", new EntityBounds(at, 50_000));
        assertFalse(under.getEntityManager().entitiesAwayFromNodes().contains(ID), "fixture: in its cells");
        var over = kind.<K>index();
        over.insert(ID, at, heldAt, "a", new EntityBounds(at, 150_000));
        assertTrue(over.getEntityManager().entitiesAwayFromNodes().contains(ID), "fixture: over the cap");

        for (var level : new byte[] { 0, 5, 9, 10, 11, 15, 21 }) {
            assertEquals(under.lookup(point, level).contains(ID), over.lookup(point, level).contains(ID),
                         "level " + level);
        }
        assertTrue(over.lookup(point, heldAt).contains(ID), "the level it is held at");

        // Split the node above the box's level, which a lookup from that level then goes down through
        for (var index : List.of(under, over)) {
            splitAt(index, point, (byte) (heldAt - 1));
        }
        for (byte level = 5; level <= heldAt; level++) {
            assertEquals(under.lookup(point, level).contains(ID), over.lookup(point, level).contains(ID),
                         "with the node above split, level " + level);
        }
        assertEquals(kind == Kind.OCTREE || kind == Kind.TETREE, over.lookup(point, (byte) (heldAt - 1)).contains(ID),
                     "from the split node");
    }

    /** Put points into the cell of {@code point} at {@code level} until a hierarchy splits it. */
    private static <K extends SpatialKey<K>> void splitAt(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                          Point3f point, byte level) {
        var cell = index.calculateSpatialIndex(point, level);
        var random = new Random(1);
        for (int added = 0; added < 8; ) {
            var near = new Point3f(point.x + random.nextInt(6_000) - 3_000, point.y + random.nextInt(6_000) - 3_000,
                                   point.z + random.nextInt(6_000) - 3_000);
            if (index.calculateSpatialIndex(near, level).equals(cell)) {
                index.insert(new LongEntityID(2000 + added++), near, level, "p");
            }
        }
    }

    /**
     * A box that is over the cap at one level and not at a coarser one: filed again there, it is in its cells and is no
     * longer looked up by its bounds, whatever is written to it afterwards.
     */
    @Test
    void aBoxFiledInItsCellsAgainIsNoLongerLookedUpByItsBounds() {
        var box = Kind.SFC.box();
        var point = Kind.SFC.inCorner();
        var moved = Kind.SFC.<MortonKey>index();
        moved.insert(ID, AT, LEVEL, "a", box);
        var reinserted = Kind.SFC.<MortonKey>index();
        reinserted.insert(ID, AT, LEVEL, "a", box);

        moved.updateEntity(ID, AT, (byte) 5);
        reinserted.insert(ID, AT, (byte) 5, "a", box);

        for (var index : List.of(moved, reinserted)) {
            index.getEntityManager().updateEntityPosition(ID, new Point3f(AT.x + 7, AT.y, AT.z));
            assertTrue(index.getEntityManager().entitiesAwayFromNodes().contains(ID), "fixture: away");
            assertFalse(index.lookup(point, LEVEL).contains(ID), "not by its bounds at the level it was over the cap");
        }
    }

    /** A box the policy never spanned is not looked for by its box, away from its nodes or not. */
    @ParameterizedTest
    @EnumSource
    void aLookupDoesNotFindAnUnspannedBoxByItsBox(Kind kind) {
        var index = kind.index(new EntitySpanningPolicy());
        index.insert(ID, AT, LEVEL, "a", new EntityBounds(AT, 100_000));
        var point = new Point3f(AT.x + 50_000, AT.y, AT.z);
        assertFalse(index.lookup(point, LEVEL).contains(ID), "in its node");

        index.getEntityManager().updateEntityPosition(ID, new Point3f(AT.x + 7, AT.y, AT.z));
        assertTrue(index.getEntityManager().entitiesAwayFromNodes().contains(ID), "fixture: away");
        assertFalse(index.lookup(point, LEVEL).contains(ID), "written directly");
    }

    /**
     * A lookup tests the boxes that are looked for by their bounds, and no other entity that is away from its node: the
     * ids of those, which count their own hashing, are not looked at.
     */
    @ParameterizedTest
    @EnumSource
    void aLookupDoesNoWorkForAnAwayEntityThatIsNotLookedForByItsBounds(Kind kind) {
        lookupWork(kind);
    }

    private static <K extends SpatialKey<K>> void lookupWork(Kind kind) {
        var hashed = new AtomicInteger();
        AbstractSpatialIndex<K, CountedID, String> index = kind.index(
        () -> new CountedID(-1, hashed), EntitySpanningPolicy.withSpanning());
        for (int i = 0; i < 200; i++) {
            var id = new CountedID(i, hashed);
            var at = new Point3f(1_500_000 + 50 * i, 1_600_000, 1_900_000);
            index.insert(id, at, LEVEL, "p");
            index.getEntityManager().updateEntityPosition(id, new Point3f(at.x + 7, at.y, at.z));
        }
        assertEquals(200, index.getEntityManager().entitiesAwayFromNodes().size(), "fixture: away");
        var far = new Point3f(1_000, 2_000, 50_000);

        hashed.set(0);
        assertTrue(index.lookup(far, LEVEL).isEmpty());
        assertEquals(0, hashed.get(), "with no box looked for by its bounds");

        var boxHashed = new AtomicInteger();
        var box = new CountedID(5_000, boxHashed);
        index.insert(box, AT, LEVEL, "a", kind.box());
        hashed.set(0);
        assertEquals(List.of(box), index.lookup(kind.inCorner(), LEVEL));
        assertTrue(index.lookup(far, LEVEL).isEmpty());
        assertEquals(0, hashed.get(), "beside one that is");

        index.removeEntity(box);
        boxHashed.set(0);
        assertTrue(index.lookup(far, LEVEL).isEmpty());
        assertEquals(0, boxHashed.get(), "a removed box is not looked at");

        index.insert(box, AT, LEVEL, "a", kind.box());
        index.clear();
        boxHashed.set(0);
        assertTrue(index.lookup(far, LEVEL).isEmpty());
        assertEquals(0, boxHashed.get(), "nor is one that was cleared away");
    }

    private record CountedID(long id, AtomicInteger hashed) implements EntityID {
        @Override
        public int hashCode() {
            hashed.incrementAndGet();
            return Long.hashCode(id);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof CountedID counted && counted.id == id;
        }

        @Override
        public int compareTo(EntityID other) {
            return Long.compare(id, ((CountedID) other).id);
        }

        @Override
        public String toDebugString() {
            return "Counted[" + id + "]";
        }
    }

    /** As a copy of it arrives: coarse in an unsplit tree, then spanned again as the tree splits. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE" })
    void aSplitDoesNotSpanABoxBelowTheLevelTheCapAllows(Kind kind) {
        respan(kind);
    }

    private static <K extends SpatialKey<K>> void respan(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();
        index.insertFromRoot(ID, AT, LEVEL, "a", kind.box());
        assertEquals(List.of(0), levels(index, ID), "fixture: one root cell in an unsplit tree");

        splitAround(index, AT);

        assertTrue(levels(index, ID).stream().allMatch(level -> level > 0 && level <= 9),
                   "as far as the cap allows: " + levels(index, ID));
        assertTrue(index.getEntitySpanCount(ID) < 500, "nodes: " + index.getEntitySpanCount(ID));
        assertFound(index, kind, ID);
    }

    /** A move files a box in the prisms it meets where it now is, as an insert does, not in the one of its position. */
    @Test
    void aMovedPrismBoxStaysInTheCellsOfItsBox() {
        var from = new Point3f(0.3f, 0.1f, 0.3f);
        var to = new Point3f(0.5f, 0.2f, 0.6f);
        var moved = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1.0f, 21);
        moved.insert(ID, from, (byte) 10, "a", around(from, 0.05f));
        var inserted = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1.0f, 21);
        inserted.insert(ID, to, (byte) 10, "a", around(to, 0.05f));
        assertTrue(inserted.getEntitySpanCount(ID) > 1, "fixture: the box spans");

        moved.updateEntity(ID, to, (byte) 10);

        assertEquals(inserted.getEntityLocations(ID), moved.getEntityLocations(ID));
    }

    private static EntityBounds around(Point3f p, float radius) {
        return new EntityBounds(new Point3f(p.x - radius, p.y - radius, p.z - radius),
                                new Point3f(p.x + radius, p.y + radius, p.z + radius));
    }

    /** Node splits pass a box down into their children only while its cells stay within the policy's limit. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE" })
    void nodeSplitsDoNotTakeABoxPastTheSpanLimit(Kind kind) {
        // above the children of one cell (8 cubes, of 6 tetrahedra each for a Tetree), and far below the hundreds of
        // cells the box takes without the limit
        passDownUnder(kind, kind == Kind.TETREE ? 64 : 16);
    }

    private static <K extends SpatialKey<K>> void passDownUnder(Kind kind, int limit) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index(spanningAtMost(limit));
        index.insertFromRoot(ID, AT, LEVEL, "a", kind.box());
        assertEquals(List.of(0), levels(index, ID), "fixture: one root cell in an unsplit tree");

        splitAround(index, AT);

        assertTrue(levels(index, ID).stream().allMatch(level -> level > 0), "passed down: " + levels(index, ID));
        assertTrue(index.getEntitySpanCount(ID) <= limit,
                   "limit " + limit + ", cells " + index.getEntitySpanCount(ID));
        assertFound(index, kind, ID);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "TETREE" })
    void anUnreachedCopyIsFiledAtTheLevelItIsHeld(Kind kind) {
        unreachedCopy(kind);
    }

    private static <K extends SpatialKey<K>> void unreachedCopy(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> source = kind.index();
        AbstractSpatialIndex<K, LongEntityID, String> target = kind.index();
        // Held coarser than it is recorded as spanned, which no walk from a root bounds
        source.insertAsHeld(ID, AT, (byte) 8, LEVEL, "a", kind.box());
        assertFalse(source.isReachedFromRoot(ID), "fixture: nothing is split above it");
        assertEquals(LEVEL, source.getEntityManager().getSpanLevel(ID), "fixture: recorded");
        var cells = source.getEntityLocations(ID);
        assertTrue(cells.size() > 1, "fixture: spanned");

        balance(source, target);

        assertEquals(cells, target.getEntityLocations(ID), "filed as it was held, at levels " + levels(target, ID));
        assertEquals(LEVEL, target.getEntityManager().getSpanLevel(ID), "and recorded as before");
    }

    @ParameterizedTest
    @EnumSource
    void aBalancerMoveKeepsABoxOverTheCapInOneNode(Kind kind) {
        balancerMove(kind);
    }

    private static <K extends SpatialKey<K>> void balancerMove(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> source = kind.index();
        AbstractSpatialIndex<K, LongEntityID, String> target = kind.index();
        source.insert(ID, AT, LEVEL, "a", kind.box());
        splitAround(source, AT);
        splitAround(target, AT);
        // The points that split the source have the same IDs in the target; only the box moves

        balance(source, target);

        assertOneNode(target, ID);
        assertFound(target, kind, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aForestMigrationKeepsABoxOverTheCapInOneNode(Kind kind) {
        migration(kind);
    }

    private static <K extends SpatialKey<K>> void migration(Kind kind) {
        var forest = new Forest<K, LongEntityID, String>();
        var first = addTree(forest, kind);
        var second = addTree(forest, kind);
        var entities = new ForestEntityManager<K, LongEntityID, String>(
        forest, new SequentialLongIDGenerator(), new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<K, LongEntityID, String> f) {
                return first;
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f to,
                                        Forest<K, LongEntityID, String> f) {
                return to.x > AT.x ? second : null;
            }
        });
        var from = forest.getTree(first).getSpatialIndex();
        var to = forest.getTree(second).getSpatialIndex();
        entities.insert(ID, "a", AT, kind.box());
        // The manager inserts at level 0; this records it as spanned at a level where it is over the cap
        from.updateEntity(ID, AT, LEVEL);
        splitAround(to, AT);

        assertTrue(entities.updatePosition(ID, new Point3f(AT.x + 64, AT.y, AT.z)));
        assertTrue(to.containsEntity(ID), "fixture: migrated");
        assertTrue(entities.updatePosition(ID, AT));

        assertOneNode(to, ID);
        if (kind == Kind.PYRAMID) {
            // No node of this index splits, so the move within the tree is at the level asked for: a walk from the
            // root would end at level 0 and file the box there
            var asked = (int) to.calculateSpatialIndex(AT, LEVEL).getLevel();
            assertTrue(asked > 0, "fixture: the position's cell at that level is below the root");
            assertEquals(List.of(asked), levels(to, ID), "held where the level asked for files the position");
        }
        assertFound(to, kind, ID);
    }

    @ParameterizedTest
    @EnumSource
    void aForestMergeKeepsABoxOverTheCapInOneNode(Kind kind) {
        merge(kind);
    }

    private static <K extends SpatialKey<K>> void merge(Kind kind) {
        var forest = new Forest<K, LongEntityID, String>();
        var source = addTree(forest, kind);
        var target = addTree(forest, kind);
        var manager = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, new SequentialLongIDGenerator()),
                                                 () -> kind.<K>index());
        var from = forest.getTree(source).getSpatialIndex();
        var to = forest.getTree(target).getSpatialIndex();
        from.insert(ID, AT, LEVEL, "a", kind.box());
        splitAround(to, AT);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertOneNode(to, ID);
        assertFound(to, kind, ID);
    }

    private static <K extends SpatialKey<K>> String addTree(Forest<K, LongEntityID, String> forest, Kind kind) {
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f((1 << 21) - 1, (1 << 21) - 1, (1 << 21) - 1));
        var id = forest.addTree(kind.<K>index(), TreeMetadata.builder()
                                                            .name(kind.name())
                                                            .treeType(switch (kind) {
                                                                case TETREE -> TreeMetadata.TreeType.TETREE;
                                                                case PYRAMID -> TreeMetadata.TreeType.PYRAMID;
                                                                default -> TreeMetadata.TreeType.OCTREE;
                                                            })
                                                            .property("initialBounds", new CubicBounds(box))
                                                            .build());
        forest.getTree(id).expandGlobalBounds(box);
        return id;
    }

    private static <K extends SpatialKey<K>> void balance(AbstractSpatialIndex<K, LongEntityID, String> source,
                                                          AbstractSpatialIndex<K, LongEntityID, String> target) {
        var trees = new HashMap<Integer, SpatialIndex<K, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        new ForestLoadBalancer<K, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(ID), 0.5), trees, (id, out) -> out.set(AT));
        assertTrue(target.containsEntity(ID), "fixture: moved");
    }

    /** Spanning that files a box in the cells of the level asked for wherever it is under the limit on those. */
    private static EntitySpanningPolicy everyCell() {
        return new EntitySpanningPolicy(EntitySpanningPolicy.SpanningStrategy.SPAN_TO_OVERLAPPING, true, 0.0f,
                                        EntitySpanningPolicy.SpanningOptimization.BALANCED,
                                        Constants.MAX_SPANNING_CELLS, false, 0.8f);
    }

    /** A box of {@code x} by {@code y} by {@code z} unit cells. */
    private static EntityBounds cells(int x, int y, int z) {
        var low = new Point3f(1_000.5f, 1_000.5f, 1_000.5f);
        return new EntityBounds(low, new Point3f(low.x + x - 1, low.y + y - 1, low.z + z - 1));
    }

    private static <K extends SpatialKey<K>> AbstractSpatialIndex<K, LongEntityID, String> holding(Kind kind,
                                                                                                  EntityBounds box) {
        var index = kind.<K>index();
        index.insert(ID, box.getCenter(), LEVEL, "a", box);
        assertEquals(LEVEL, index.getEntityManager().getSpanLevel(ID), "the level asked for is recorded");
        assertTrue(index.lookup(box.getMin(), LEVEL).contains(ID), "a lookup in a corner of the box");
        assertTrue(index.lookup(box.getMax(), LEVEL).contains(ID), "a lookup in the far corner");
        return index;
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "SFC" })
    void aBoxOfAsManyCellsAsOneEntityMaySpanIsSpannedAtTheLevelAskedFor(Kind kind) {
        var index = holding(kind, cells(10, 10, 10));

        assertEquals(1_000, index.getEntitySpanCount(ID));
        assertEquals(LEVEL, heldAt(index, ID));
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "SFC" })
    void aBoxOfOneCellMoreIsFiledInCoarserCells(Kind kind) {
        var index = holding(kind, cells(7, 11, 13));

        var nodes = index.getEntitySpanCount(ID);
        assertTrue(nodes > 1 && nodes <= 1_000, () -> "cells: " + nodes);
        assertTrue(levels(index, ID).stream().allMatch(level -> level < LEVEL), () -> "levels " + levels(index, ID));
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "SFC" })
    void aBoxOfAsManyCellsAsTheLimitIsFiledInCoarserCells(Kind kind) {
        var index = holding(kind, cells(100, 100, 100));

        var nodes = index.getEntitySpanCount(ID);
        assertTrue(nodes > 1 && nodes <= 1_000, () -> "cells: " + nodes);
    }

    /**
     * Every query tests each entity that is away from its nodes one by one, and the occlusion cull leaves it out of its
     * node tests, so a box that its coarser cells cover is not one of them.
     */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "SFC", "PYRAMID" })
    void aBoxFiledInCoarserCellsIsNotAwayFromThem(Kind kind) {
        // z well under x and y, so that the box is clear of the part between a pyramid index's roots
        var low = new Point3f(1_000_000.5f, 1_000_000.5f, 5_000.5f);
        var index = holding(kind, new EntityBounds(low, new Point3f(low.x + 6, low.y + 10, low.z + 12)));

        assertTrue(levels(index, ID).stream().allMatch(level -> level < LEVEL), () -> "levels " + levels(index, ID));
        assertFalse(index.getEntityManager().entitiesAwayFromNodes().contains(ID), "reached through its cells");
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> smallSpanLimits() {
        return java.util.Arrays.stream(Kind.values())
                               .flatMap(kind -> java.util.stream.IntStream.of(1, 4, 8)
                                                                          .mapToObj(limit -> org.junit.jupiter.params.provider.Arguments.of(kind,
                                                                                                                                            limit)));
    }

    /**
     * A limit so small that the box goes up to the coarsest levels, past the last at which a Pyramid index files it in
     * elements: a lookup at the level asked for still returns it at every point of the box.
     */
    @ParameterizedTest(name = "{0}, at most {1}")
    @MethodSource("smallSpanLimits")
    void aLookupFindsABoxFiledCoarserUnderASmallSpanLimit(Kind kind, int limit) {
        var index = kind.index(spanningAtMost(limit));
        // z well under x and y, clear of the part between a pyramid index's roots
        var at = new Point3f(1 << 20, 1 << 20, 100_000);
        var box = new EntityBounds(at, 5_000);
        var level = (byte) 10;
        index.insert(ID, at, level, "a", box);

        assertFoundAtEveryLatticePoint(index, box, level);
    }

    /** A Prism makes a box coarser to keep it in few prisms, so the wider the box the coarser the level it goes up to. */
    @ParameterizedTest
    @ValueSource(floats = { 0.01f, 0.1f, 0.19f })
    void aLookupFindsABoxFiledInCoarserPrisms(float radius) {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1.0f, 21);
        var at = new Point3f(0.5f, 0.2f, 0.5f);
        var box = new EntityBounds(at, radius);
        index.insert(ID, at, (byte) 10, "a", box);

        assertFoundAtEveryLatticePoint(index, box, (byte) 10);
    }

    private static void assertFoundAtEveryLatticePoint(AbstractSpatialIndex<?, LongEntityID, String> index,
                                                       EntityBounds box, byte level) {
        for (var x = 0; x <= 4; x++) {
            for (var y = 0; y <= 4; y++) {
                for (var z = 0; z <= 4; z++) {
                    var point = new Point3f(box.getMinX() + (box.getMaxX() - box.getMinX()) * x / 4,
                                            box.getMinY() + (box.getMaxY() - box.getMinY()) * y / 4,
                                            box.getMinZ() + (box.getMaxZ() - box.getMinZ()) * z / 4);
                    assertTrue(index.lookup(point, level).contains(ID), () -> "lookup at " + point);
                }
            }
        }
    }

    private static EntitySpanningPolicy spanningAtMost(int cells) {
        return new EntitySpanningPolicy(EntitySpanningPolicy.SpanningStrategy.SPAN_TO_OVERLAPPING, true, 0.0f,
                                        EntitySpanningPolicy.SpanningOptimization.BALANCED, cells, false, 0.8f);
    }

    @Test
    void aBoxFiledInCoarserPrismsIsNotAwayFromThem() {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1.0f, 21);
        var box = new EntityBounds(new Point3f(0.5f, 0.2f, 0.5f), 0.01f);
        index.insert(ID, new Point3f(0.5f, 0.2f, 0.5f), (byte) 10, "a", box);

        assertTrue(index.getEntityLocations(ID).stream().allMatch(key -> key.getLevel() < 10), "filed coarser");
        assertTrue(index.lookup(box.getMin(), (byte) 10).contains(ID), "a lookup at the level asked for");
        assertFalse(index.getEntityManager().entitiesAwayFromNodes().contains(ID), "reached through its cells");
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "SFC" })
    void aBoxOfOneCellMoreThanTheLimitIsHeldInOneNode(Kind kind) {
        var index = holding(kind, cells(101, 9_901, 1));

        assertOneNode(index, ID);
        assertEquals(LEVEL, heldAt(index, ID), "the node of its position, not coarser cells");
        assertTrue(index.getEntityManager().entitiesAwayFromNodes().contains(ID), "found by its bounds");
    }
}
