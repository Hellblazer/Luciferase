// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismGeometry;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity with bounds reaching over several cells is filed in each of them, so that a query touching only the far part
 * of its box finds it, on every index.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class BoundedEntitySpanningTest {

    private static final float WORLD = 1 << 16;

    /** The most prisms one box is filed in. */
    private static final int MOST_PRISMS = 4;

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        /** The level of cells 2048 wide: the cube indices reach to 2^21, the prism index here to 2^16. */
        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            return create(100);
        }

        /** An index whose nodes hold {@code perNode} entities before they split, where they do. */
        AbstractSpatialIndex<?, LongEntityID, String> create(int perNode) {
            var ids = new SequentialLongIDGenerator();
            var spanning = com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy.withSpanning();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, perNode, (byte) 21, spanning);
                case TETREE -> new Tetree<LongEntityID, String>(ids, perNode, (byte) 21, spanning);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, perNode, (byte) 21, spanning);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, perNode, (byte) 21, spanning);
                case PRISM -> new Prism<LongEntityID, String>(ids, WORLD, 21);
            };
        }
    }

    /** A long thin box from near its position to far along x. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aQueryTouchingOnlyTheFarPartOfABoxFindsIt(Index kind) {
        var index = kind.create();
        var level = kind.level;
        var box = new LongEntityID(1000);
        var position = new Point3f(1500, 1500, 1200);
        index.insert(box, position, level, "box",
                     new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(30_000, 3000, 1500)));
        var far = new Point3f(29_500, 2000, 1200);
        var point = new LongEntityID(1001);
        index.insert(point, far, level, "point");

        var missing = new ArrayList<String>();
        if (index.getEntitySpanCount(box) <= 1) {
            missing.add("one cell only");
        }
        if (!index.entitiesInRegion(new Spatial.Cube(28_900, 1900, 1100, 200)).contains(box)) {
            missing.add("region");
        }
        var ray = new Ray3D(new Point3f(28_000, 60_000, 1200), new Vector3f(0, -1, 0));
        if (index.rayIntersectAll(ray).stream().noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("ray");
        }
        if (index.findCollisions(point).stream().noneMatch(pair -> pair.involves(box))) {
            missing.add("collision");
        }
        if (index.planeIntersectAll(Plane3D.parallelToYZ(29_500))
                 .stream()
                 .noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("plane");
        }
        if (!index.lookup(far, level).contains(box)) {
            missing.add("lookup");
        }
        if (index.bounding(new Spatial.Cube(28_900, 1900, 1100, 200)).noneMatch(node -> node.entityIds().contains(box))) {
            missing.add("bounding");
        }

        assertEquals(List.of(), missing, "queries that miss the far part of the box");

        // filed in several cells, it is still one entity
        assertEquals(1, index.rayIntersectAll(ray).stream().filter(hit -> hit.entityId().equals(box)).count(), "ray");
        assertEquals(1, index.planeIntersectAll(Plane3D.parallelToYZ(29_500))
                             .stream()
                             .filter(hit -> hit.entityId().equals(box))
                             .count(), "plane");
        assertEquals(1, index.kNearestNeighbors(position, 5, Float.MAX_VALUE).stream().filter(box::equals).count(),
                     "neighbours");
        assertEquals(1, index.entitiesInRegion(new Spatial.Cube(0, 0, 0, 40_000)).stream().filter(box::equals).count(),
                     "region");
        assertEquals(1, index.findAllCollisions().stream().filter(pair -> pair.involves(box)).count(), "collisions");
    }

    /** Whatever cell a position inside the box is filed in, that cell lists the box. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aLookupAnywhereInTheBoxFindsIt(Index kind) {
        var random = new Random(0x5eed);
        var top = kind == Index.PRISM ? WORLD : (float) Constants.MAX_COORD;
        var missed = 0;
        for (int i = 0; i < 12; i++) {
            var index = kind.create();
            var id = new LongEntityID(i);
            var min = new float[3];
            var max = new float[3];
            for (int axis = 0; axis < 3; axis++) {
                min[axis] = random.nextFloat() * (top - 20_000);
                max[axis] = min[axis] + 2500 + random.nextFloat() * 10_000;
            }
            var bounds = new EntityBounds(new Point3f(min[0], min[1], min[2]), new Point3f(max[0], max[1], max[2]));
            index.insert(id, bounds.getCenter(), kind.level, "box", bounds);
            for (int probe = 0; probe < 400; probe++) {
                var inside = new Point3f(min[0] + random.nextFloat() * (max[0] - min[0]),
                                         min[1] + random.nextFloat() * (max[1] - min[1]),
                                         min[2] + random.nextFloat() * (max[2] - min[2]));
                if (!index.lookup(inside, kind.level).contains(id)) {
                    missed++;
                }
            }
        }
        assertEquals(0, missed, "positions of the box whose cell does not list it, of 4800");
    }

    /** A box may reach out of the coordinates the index covers: the part inside is filed, the entity is found. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxReachingOutOfTheDomainIsStoredAndFound(Index kind) {
        var index = kind.create();
        var top = kind == Index.PRISM ? WORLD : (float) Constants.MAX_COORD;
        var low = new LongEntityID(1);
        index.insert(low, new Point3f(1000, 1000, 1000), kind.level, "low",
                     new EntityBounds(new Point3f(-3000, -3000, -3000), new Point3f(5000, 2000, 2000)));
        var high = new LongEntityID(2);
        index.insert(high, new Point3f(top - 1000, top - 1000, top - 1000), kind.level, "high",
                     new EntityBounds(new Point3f(top - 5000, top - 2000, top - 2000),
                                      new Point3f(top + 3000, top + 3000, top + 3000)));

        assertTrue(index.getEntitySpanCount(low) > 1 && index.getEntitySpanCount(high) > 1, "filed in several cells");
        assertTrue(index.lookup(new Point3f(4500, 1000, 1000), kind.level).contains(low), "far part of the low box");
        assertTrue(index.lookup(new Point3f(top - 4500, top - 1000, top - 1000), kind.level).contains(high),
                   "far part of the high box");
    }

    /** Splitting a node an entity is filed in beside others leaves the node's part of its box listing it. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aSplitNodeKeepsTheBoxesThatReachIt(Index kind) {
        var index = kind.create(2);
        var box = new LongEntityID(1000);
        var level = kind.level;
        index.insert(box, new Point3f(1500, 1500, 1200), level, "box",
                     new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(30_000, 3000, 1500)));
        var far = new Point3f(29_500, 2000, 1200);
        for (int i = 0; i < 12; i++) {
            index.insert(new LongEntityID(i), new Point3f(29_450 + i * 9, 1990 + i * 2, 1190 + i), level, "p");
        }

        assertTrue(index.lookup(far, level).contains(box), "lookup where the node split");
        assertTrue(index.bounding(new Spatial.Cube(29_400, 1900, 1100, 200))
                        .anyMatch(node -> node.entityIds().contains(box)), "bounding where the node split");

        // and a box that arrives after the split
        var late = new LongEntityID(1001);
        index.insert(late, new Point3f(1500, 1500, 1200), level, "late",
                     new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(30_000, 3000, 1500)));
        assertTrue(index.lookup(far, level).contains(late), "lookup of a box inserted after the split");
    }

    /**
     * A box far larger than the cells of its level is filed in coarser ones, no more of them than the spanning policy
     * lets one entity span, 16 on a prism index, and every query still finds it, also after the cells it is filed in
     * have split.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aHugeBoxAtAFineLevelSpansABoundedNumberOfCellsAndIsFoundByEveryQuery(Index kind) {
        var index = kind.create(2);
        var most = kind == Index.PRISM ? MOST_PRISMS
                                       : com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy.withSpanning()
                                                                                                      .getMaxSpanNodes();
        // cells 64 wide in the cube indices, 32 in the prism index: the box holds more than 100,000 of them
        var fine = (byte) (kind == Index.PRISM ? 11 : 15);
        var bounds = new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(30_000, 3000, 1500));
        var far = new Point3f(29_500, 2000, 1200);
        var box = new LongEntityID(1000);
        index.insert(box, new Point3f(1500, 1500, 1200), fine, "box", bounds);
        var span = index.getEntitySpanCount(box);
        assertTrue(span > 1 && span <= most, "cells the box is filed in: " + span);
        assertEveryQueryFinds(index, kind, box, far, fine, "as inserted");

        // boxes and points enough to split the cells the box is filed in, where the index splits
        var boxes = new ArrayList<LongEntityID>();
        for (int i = 0; i < 4; i++) {
            var more = new LongEntityID(2000 + i);
            index.insert(more, new Point3f(1500, 1500, 1200), fine, "more", bounds);
            boxes.add(more);
        }
        for (int i = 0; i < 12; i++) {
            index.insert(new LongEntityID(i), new Point3f(29_450 + i * 9, 1990 + i * 2, 1190 + i), fine, "p");
        }
        boxes.add(box);
        for (var id : boxes) {
            var after = index.getEntitySpanCount(id);
            assertTrue(after >= 1 && after <= most, "cells " + id + " is filed in after splits: " + after);
            assertTrue(index.lookup(far, fine).contains(id), "lookup of " + id + " after splits");
        }
        assertEveryQueryFinds(index, kind, box, far, fine, "after splits");
    }

    private static void assertEveryQueryFinds(AbstractSpatialIndex<?, LongEntityID, String> index, Index kind,
                                              LongEntityID box, Point3f far, byte level, String when) {
        var missing = new ArrayList<String>();
        var region = new Spatial.Cube(far.x - 100, far.y - 100, far.z - 100, 200);
        if (!index.lookup(far, level).contains(box)) {
            missing.add("lookup");
        }
        // a flat index splits no node, and answers for a box filed coarser at the level asked for, not at finer ones
        var flat = kind == Index.SFC_ARRAY || kind == Index.PRISM;
        if (!flat && !index.lookup(far, (byte) 21).contains(box)) {
            missing.add("lookup at the finest level");
        }
        if (!index.entitiesInRegion(region).contains(box)) {
            missing.add("region");
        }
        if (index.bounding(region).noneMatch(node -> node.entityIds().contains(box))) {
            missing.add("bounding");
        }
        var ray = new Ray3D(new Point3f(far.x, 60_000, far.z), new Vector3f(0, -1, 0));
        if (index.rayIntersectAll(ray).stream().noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("ray");
        }
        if (index.planeIntersectAll(Plane3D.parallelToYZ(far.x))
                 .stream()
                 .noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("plane");
        }
        var probe = new LongEntityID(5000);
        index.insert(probe, far, level, "probe");
        if (index.findCollisions(probe).stream().noneMatch(pair -> pair.involves(box))) {
            missing.add("collision");
        }
        index.removeEntity(probe);
        // the cube 200 wide around the far point: a frustum's inside is the negative side of each plane
        var frustum = new Frustum3D(new Plane3D(0, 0, -1, far.z - 100), new Plane3D(0, 0, 1, -(far.z + 100)),
                                    new Plane3D(-1, 0, 0, far.x - 100), new Plane3D(1, 0, 0, -(far.x + 100)),
                                    new Plane3D(0, 1, 0, -(far.y + 100)), new Plane3D(0, -1, 0, far.y - 100));
        assertTrue(frustum.containsPoint(far), "the frustum holds the far point");
        if (index.frustumCullVisible(frustum, far).stream().noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("frustum");
        }
        if (!index.kNearestNeighbors(new Point3f(1500, 1500, 1200), 30, Float.MAX_VALUE).contains(box)) {
            missing.add("neighbours");
        }
        assertEquals(List.of(), missing, "queries that miss the huge box " + when);
    }

    /**
     * The prisms that list a box are the ones it reaches: every prism it shares a volume with, and none it does not
     * touch, at the finest level, up to the one asked for, at which the grid squares the box meets hold no more than
     * {@link #MOST_PRISMS} prisms, or at the floor two levels past the box's size level if that is finer. The last four
     * boxes are about the middle of the world on every axis, which the limit alone would take to the root. The oracle separates each prism from the box along the box's axes and the triangle's
     * edge normals.
     */
    @Test
    void aBoxIsListedInThePrismsItReaches() {
        float world = 16;
        byte level = 3;
        float size = world / (1 << level);
        var random = new Random(0x5eed);
        var cellsAtLevel = new ArrayList<HashSet<PrismKey>>();
        for (byte at = 0; at <= level; at++) {
            cellsAtLevel.add(cellsAt(world, at));
            assertEquals(2 << (3 * at), cellsAtLevel.get(at).size());
        }

        var wrong = new ArrayList<String>();
        var asAsked = 0;
        var atTheFloor = 0;
        for (int i = 0; i < 44; i++) {
            var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
            var min = new float[3];
            var max = new float[3];
            for (int axis = 0; axis < 3; axis++) {
                // half of them with faces on the faces of cells
                var from = random.nextFloat() * world * 0.6f;
                // every other pair small, so that some stay at the level asked for
                var extent = i % 4 < 2 ? size * 2 + random.nextFloat() * world * 0.35f
                                       : size * (0.05f + 0.35f * random.nextFloat());
                if (i % 2 == 0) {
                    from = size * (int) (from / size);
                    extent = size * (int) (extent / size);
                }
                if (i >= 40) {
                    extent = size * 0.02f * (i - 39);
                    from = world / 2 - extent / 2;
                }
                min[axis] = from;
                max[axis] = from + extent;
            }
            var id = new LongEntityID(i);
            var bounds = new EntityBounds(new Point3f(min[0], min[1], min[2]), new Point3f(max[0], max[1], max[2]));
            index.insert(id, bounds.getCenter(), level, "box", bounds);

            var listed = new HashSet<PrismKey>();
            index.nodes().filter(node -> node.entityIds().contains(id)).forEach(node -> listed.add(node.sfcIndex()));
            var expected = filingLevel(world, level, min, max);
            asAsked += expected == level ? 1 : 0;
            atTheFloor += index.getEntitySpanCount(id) > MOST_PRISMS ? 1 : 0;
            var keys = cellsAtLevel.get(expected);
            if (!keys.containsAll(listed)) {
                wrong.add("box " + i + ": listed outside level " + expected);
            }
            var missed = keys.stream()
                             .filter(key -> reaches(key, world, min, max, true) && !listed.contains(key))
                             .count();
            var extra = listed.stream().filter(key -> !reaches(key, world, min, max, false)).count();
            if (missed + extra > 0) {
                wrong.add("box " + i + ": " + missed + " missed, " + extra + " extra of " + listed.size());
            }
        }
        assertEquals(List.of(), wrong);
        assertTrue(asAsked > 5 && asAsked < 35, "boxes filed at the level asked for: " + asAsked);
        assertTrue(atTheFloor >= 4, "boxes over the limit, at their floor: " + atTheFloor);

        // a box reaching out of the world is listed in the cells inside it
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
        var everywhere = new EntityBounds(new Point3f(-50, -50, -50), new Point3f(50, 50, 50));
        for (var asked : new byte[] { 2, 12 }) {
            // 128 prisms at level 2 and 16 at level 1 reach it: it is listed in the 2 of level 0
            var id = new LongEntityID(100 + asked);
            index.insert(id, new Point3f(1, 1, 1), asked, "box", everywhere);
            assertEquals(cellsAtLevel.get(0).size(), index.getEntitySpanCount(id), "every cell of level 0");
            assertTrue(index.bounding(new Spatial.Cube(15, 15, 15, 0.5f))
                            .anyMatch(node -> node.entityIds().contains(id)), "the far corner lists it");
        }
    }

    /**
     * Boxes a few hundredths of the world wide, filed far below them, take at most {@link #MOST_PRISMS} prisms each, or,
     * where they cross a face of a coarse level, the few more they reach two levels past their size level.
     */
    @Test
    void aPrismBoxSpansAFewPrisms() {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1, 21);
        var random = new Random(0x5eed);
        var widest = 0;
        var boxes = 400;
        for (int i = 0; i < boxes; i++) {
            var half = 0.003f + random.nextFloat() * 0.007f;
            var centre = new Point3f(0.02f + random.nextFloat() * 0.96f, 0.02f + random.nextFloat() * 0.96f,
                                     0.02f + random.nextFloat() * 0.96f);
            var id = new LongEntityID(i);
            index.insert(id, centre, (byte) 10, "box",
                         new EntityBounds(new Point3f(centre.x - half, centre.y - half, centre.z - half),
                                          new Point3f(centre.x + half, centre.y + half, centre.z + half)));
            widest = Math.max(widest, index.getEntitySpanCount(id));
            for (var corner = 0; corner < 8; corner++) {
                var inside = new Point3f(centre.x + ((corner & 1) == 0 ? -0.99f : 0.99f) * half,
                                         centre.y + ((corner & 2) == 0 ? -0.99f : 0.99f) * half,
                                         centre.z + ((corner & 4) == 0 ? -0.99f : 0.99f) * half);
                assertTrue(index.lookup(inside, (byte) 10).contains(id), "lookup at a corner of box " + i);
            }
        }
        assertTrue(widest > MOST_PRISMS && widest <= Prism.MOST_PRISMS_AT_THE_FLOOR,
                   "prisms one box is listed in: " + widest);
        var entries = index.nodes().mapToLong(node -> node.entityIds().size()).sum();
        assertTrue(entries <= (long) MOST_PRISMS * boxes, "node entries for " + boxes + " boxes: " + entries);
    }

    /** Collisions between boxes from a tenth of a cell to thirty cells wide, filed at different levels, against all pairs. */
    @Test
    void prismBoxesOfVeryDifferentSizesCollide() {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
        var random = new Random(0x5eed);
        float cell = WORLD / (1 << 5);
        var boxes = new ArrayList<EntityBounds>();
        for (int i = 0; i < 150; i++) {
            var min = new float[3];
            var max = new float[3];
            var width = cell * (float) Math.pow(300, random.nextFloat()) * 0.1f;
            for (int axis = 0; axis < 3; axis++) {
                min[axis] = random.nextFloat() * (WORLD - width);
                max[axis] = min[axis] + width * (0.5f + 0.5f * random.nextFloat());
            }
            var bounds = new EntityBounds(new Point3f(min[0], min[1], min[2]), new Point3f(max[0], max[1], max[2]));
            boxes.add(bounds);
            index.insert(new LongEntityID(i), bounds.getCenter(), (byte) 5, "box", bounds);
        }

        var expected = new HashSet<String>();
        var levels = new HashSet<Byte>();
        for (int i = 0; i < boxes.size(); i++) {
            for (int j = i + 1; j < boxes.size(); j++) {
                if (overlap(boxes.get(i), boxes.get(j))) {
                    expected.add(i + "," + j);
                }
            }
        }
        index.nodes().forEach(node -> levels.add(node.sfcIndex().getLevel()));
        assertTrue(levels.size() > 2 && expected.size() > 100, "levels " + levels + ", pairs " + expected.size());

        var all = new HashSet<String>();
        index.findAllCollisions()
             .forEach(pair -> all.add(pairOf(pair.entityId1().getValue(), pair.entityId2().getValue())));
        assertEquals(expected, all, "all collisions");
        for (int i = 0; i < boxes.size(); i++) {
            var id = new LongEntityID(i);
            var mine = new HashSet<String>();
            index.findCollisions(id)
                 .forEach(pair -> mine.add(pairOf(pair.entityId1().getValue(), pair.entityId2().getValue())));
            var want = new HashSet<String>();
            for (var pair : expected) {
                var ends = pair.split(",");
                if (ends[0].equals("" + i) || ends[1].equals("" + i)) {
                    want.add(pair);
                }
            }
            assertEquals(want, mine, "collisions of " + i);
        }
    }

    private static String pairOf(long a, long b) {
        return Math.min(a, b) + "," + Math.max(a, b);
    }

    private static boolean overlap(EntityBounds a, EntityBounds b) {
        return a.getMinX() <= b.getMaxX() && b.getMinX() <= a.getMaxX() && a.getMinY() <= b.getMaxY()
        && b.getMinY() <= a.getMaxY() && a.getMinZ() <= b.getMaxZ() && b.getMinZ() <= a.getMaxZ();
    }

    /**
     * The finest level up to the one asked for at which the grid squares the box meets hold no more than
     * {@link #MOST_PRISMS} prisms, or the floor: two levels past the finest level whose cells are at least as wide as
     * the box.
     */
    private static byte filingLevel(float world, byte asked, float[] min, float[] max) {
        var widest = 0.0;
        for (int axis = 0; axis < 3; axis++) {
            widest = Math.max(widest, (double) Math.min(max[axis], world) - Math.max(min[axis], 0));
        }
        var sizeLevel = (int) asked;
        while (sizeLevel > 0 && world / (1 << sizeLevel) < widest) {
            sizeLevel--;
        }
        for (byte at = asked; at > 0; at--) {
            var size = world / (1 << at);
            var prisms = 2;
            for (int axis = 0; axis < 3; axis++) {
                var last = Math.min((1 << at) - 1, (int) Math.floor(max[axis] / size));
                prisms *= last - Math.max(0, (int) Math.floor(min[axis] / size)) + 1;
            }
            if (prisms <= MOST_PRISMS || at <= sizeLevel - 2) {
                return at;
            }
        }
        return 0;
    }

    /** The keys of all the prisms at the level. */
    private static HashSet<PrismKey> cellsAt(float world, byte level) {
        var probe = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
        var n = 1 << level;
        var size = world / n;
        var id = 0;
        for (int x = 0; x < n; x++) {
            for (int y = 0; y < n; y++) {
                for (int z = 0; z < n; z++) {
                    probe.insert(new LongEntityID(id++), new Point3f((x + 0.75f) * size, (y + 0.25f) * size,
                                                                     (z + 0.5f) * size), level, "a");
                    probe.insert(new LongEntityID(id++), new Point3f((x + 0.25f) * size, (y + 0.75f) * size,
                                                                     (z + 0.5f) * size), level, "b");
                }
            }
        }
        var keys = new HashSet<PrismKey>();
        probe.nodes().forEach(node -> keys.add(node.sfcIndex()));
        return keys;
    }

    /** Whether the prism and the box share a volume ({@code strictly}), or at least touch. */
    private static boolean reaches(PrismKey key, float world, float[] min, float[] max, boolean strictly) {
        var vertices = PrismGeometry.getVertices(key);
        vertices.forEach(v -> v.scale(world));
        var axes = new ArrayList<double[]>(List.of(new double[] { 1, 0, 0 }, new double[] { 0, 1, 0 },
                                                   new double[] { 0, 0, 1 }));
        for (int i = 0; i < 3; i++) {
            var a = vertices.get(i);
            var b = vertices.get((i + 1) % 3);
            axes.add(new double[] { (double) b.y - a.y, (double) a.x - b.x, 0 });
        }
        for (var axis : axes) {
            double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
            for (var v : vertices) {
                var at = axis[0] * v.x + axis[1] * v.y + axis[2] * v.z;
                low = Math.min(low, at);
                high = Math.max(high, at);
            }
            double boxLow = 0, boxHigh = 0;
            for (int i = 0; i < 3; i++) {
                boxLow += Math.min(axis[i] * min[i], axis[i] * max[i]);
                boxHigh += Math.max(axis[i] * min[i], axis[i] * max[i]);
            }
            var apart = strictly ? high <= boxLow || boxHigh <= low : high < boxLow || boxHigh < low;
            if (apart) {
                return false;
            }
        }
        return true;
    }
}
