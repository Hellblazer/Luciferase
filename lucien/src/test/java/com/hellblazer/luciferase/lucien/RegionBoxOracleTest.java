// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The region queries of every index against a scan of the entities: an entity with a box is found wherever its box
 * reaches, not only in the cells it is filed in, under the index's default spanning policy and with spanning.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class RegionBoxOracleTest {

    private static final int ENTITIES = 600;

    enum Index {
        OCTREE((byte) 10), SFC_ARRAY((byte) 10), TETREE((byte) 10), PYRAMID((byte) 10), PRISM((byte) 5);

        private final byte level;

        Index(byte level) {
            this.level = level;
        }

        private AbstractSpatialIndex<?, LongEntityID, String> create(boolean spanning) {
            return create(spanning, 100);
        }

        private AbstractSpatialIndex<?, LongEntityID, String> create(Mode mode, int perNode) {
            var index = create(mode != Mode.DEFAULT, perNode);
            return mode == Mode.LIMITED ? SmallSpanLimit.apply(index) : index;
        }

        private AbstractSpatialIndex<?, LongEntityID, String> create(boolean spanning, int perNode) {
            var ids = new SequentialLongIDGenerator();
            var policy = spanning ? EntitySpanningPolicy.withSpanning() : new EntitySpanningPolicy();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, perNode, (byte) 21, policy);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, perNode, (byte) 21, policy);
                case TETREE -> new Tetree<LongEntityID, String>(ids, perNode, (byte) 21, policy);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, perNode, (byte) 21, policy);
                // a prism always spans
                case PRISM -> new Prism<LongEntityID, String>(ids, 65_536, 21);
            };
        }
    }

    /** Spanning off, spanning on, and spanning under a small limit, which files boxes in coarser cells. */
    private enum Mode {
        DEFAULT, SPANNING, LIMITED
    }

    /** What an entity occupies: its box, or the point where it is. */
    private record Extent(float loX, float loY, float loZ, float hiX, float hiY, float hiZ, boolean boxed) {

        private boolean meets(float[] low, float[] high) {
            return loX <= high[0] && hiX >= low[0] && loY <= high[1] && hiY >= low[1] && loZ <= high[2]
            && hiZ >= low[2];
        }

        /** Whether the convex volume holds every corner, and so the whole extent. */
        private boolean within(Points volume) {
            for (var corner = 0; corner < 8; corner++) {
                if (!volume.contains((corner & 1) == 0 ? loX : hiX, (corner & 2) == 0 ? loY : hiY,
                                     (corner & 4) == 0 ? loZ : hiZ)) {
                    return false;
                }
            }
            return true;
        }

        private boolean meets(Spatial.Sphere sphere) {
            var x = Math.max(0, Math.max(loX - sphere.centerX(), sphere.centerX() - hiX));
            var y = Math.max(0, Math.max(loY - sphere.centerY(), sphere.centerY() - hiY));
            var z = Math.max(0, Math.max(loZ - sphere.centerZ(), sphere.centerZ() - hiZ));
            return x * x + y * y + z * z <= sphere.radius() * sphere.radius();
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void regionQueriesFindABoxWhereverItReaches(Index kind) {
        var missed = new TreeSet<String>();
        for (var mode : Mode.values()) {
            var random = new Random(0x8e9 + kind.ordinal());
            var index = kind.create(mode, 100);
            var extents = fill(index, kind.level, random, 2);
            if (mode == Mode.LIMITED) {
                assertFiledCoarser(index, extents, kind.level);
            }
            check(index, extents, kind.level, random, mode + ": ", missed);
        }
        assertEquals(Set.of(), missed);
    }

    /** The SFC range query walks the cells of one level, and returns what is filed at any other too. */
    @Test
    void entitiesInRegionSFCReturnsWhateverLevelAnEntityIsFiledAt() {
        var index = new SFCArrayIndex<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 21,
                                                            EntitySpanningPolicy.withSpanning());
        // apart along y, each in cells of its own, so that no point is returned for sharing a node with a box
        var coarsePoint = new LongEntityID(1);
        index.insert(coarsePoint, new Point3f(100_000, 300_000, 1000), (byte) 5, "p");
        var finePoint = new LongEntityID(2);
        index.insert(finePoint, new Point3f(100_000, 400_000, 1000), (byte) 15, "p");
        var coarseBox = new LongEntityID(3);
        index.insert(coarseBox, new Point3f(100_000, 1000, 1000), (byte) 5, "b",
                     new EntityBounds(new Point3f(99_990, 990, 990), new Point3f(100_010, 1010, 1010)));
        // some 3,000 cells at level 10, so filed coarser
        var coarsened = new LongEntityID(4);
        index.insert(coarsened, new Point3f(150_000, 550_000, 1000), (byte) 10, "b",
                     new EntityBounds(new Point3f(99_000, 500_000, 900), new Point3f(160_000, 600_000, 3000)));
        assertTrue(index.nodes().noneMatch(node -> node.sfcIndex().getLevel() == 10), "fixture: nothing at level 10");

        var found = index.entitiesInRegionSFC(new VolumeBounds(99_995, 995, 995, 100_020, 560_000, 1020), (byte) 10);

        assertEquals(Set.of(coarsePoint, finePoint, coarseBox, coarsened), Set.copyOf(found));
    }

    /** An index that has never held a box answers as before: the node union pass adds nothing. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void regionQueriesOfPointsAreUnchanged(Index kind) {
        var random = new Random(0x61 + kind.ordinal());
        var index = kind.create(false);
        var extents = fill(index, kind.level, random, 0);
        var missed = new TreeSet<String>();
        check(index, extents, kind.level, random, "points: ", missed);
        assertEquals(Set.of(), missed);
    }

    /** A box changed where it is, and one an update moved, is found where it now reaches. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aResizedOrMovedBoxIsFoundWhereItNowReaches(Index kind) {
        var u = kind == Index.PRISM ? 1024f : 2048f;
        var missed = new TreeSet<String>();
        for (var mode : Mode.values()) {
            var index = kind.create(mode, 8);
            var id = new LongEntityID(1);
            index.insert(id, new Point3f(10 * u, 10 * u, 10 * u), (byte) 8, "box",
                         new EntityBounds(new Point3f(9 * u, 9 * u, 9 * u), new Point3f(11 * u, 11 * u, 11 * u)));

            index.getEntityManager()
                 .setEntityBounds(id, new EntityBounds(new Point3f(2 * u, 2 * u, 2 * u),
                                                       new Point3f(18 * u, 18 * u, 18 * u)));
            findsAtItsFarCorner(index, id, mode + " resized", missed);

            index.updateEntity(id, new Point3f(30 * u, 30 * u, 10 * u), (byte) 8);
            if (mode == Mode.LIMITED) {
                // filed again by the box it was resized to, which the limit puts in coarser cells
                assertTrue(SmallSpanLimit.spansWithin(index, List.of(id)), "the moved box is within the limit");
                assertTrue(SmallSpanLimit.filedCoarser(index, id, (byte) 8), "the moved box is filed coarser");
            }
            findsAtItsFarCorner(index, id, mode + " moved", missed);
        }
        assertEquals(Set.of(), missed);
    }

    /** A box in a cell that splits, under entities that fill it, is still found at its far side. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxInASplitNodeIsFoundAtItsFarSide(Index kind) {
        var missed = new TreeSet<String>();
        for (var mode : Mode.values()) {
            var index = kind.create(mode, 3);
            // a level 4 cell is 131072 wide, so the box is within one; the prism's world is 65536
            var far = kind == Index.PRISM ? 30_000f : 100_000f;
            var near = kind == Index.PRISM ? 2000f : 80_000f;
            var level = (byte) (kind == Index.PRISM ? 1 : 4);
            var id = new LongEntityID(1);
            index.insert(id, new Point3f(5000, 5000, 5000), level, "box",
                         new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(far, far, far)));
            for (int i = 0; i < 7; i++) {
                index.insert(new LongEntityID(2 + i), new Point3f((i & 1) != 0 ? near : 2000, (i & 2) != 0 ? near : 2000,
                                                                  (i & 4) != 0 ? near : 2000), level, "p");
            }
            // Only an Octree and a Tetree split a node. The other three never move a filed box into finer cells, so
            // the assertion below cannot fail for them; that the limit is kept is asserted for all five where a box is
            // inserted and where one is moved
            if (mode != Mode.LIMITED) {
                assertEquals(index.hasNodeHierarchy(),
                             index.nodes().anyMatch(node -> node.sfcIndex().getLevel() > level), mode + ": split");
            }
            if (mode == Mode.LIMITED) {
                // where a node splits, its children would take the box past the limit, so it is not moved into them
                assertTrue(index.getEntityLocations(id).stream().allMatch(key -> key.getLevel() <= level),
                           "the box is in no cell finer than it was asked for: " + index.getEntityLocations(id));
            }
            findsAtItsFarCorner(index, id, mode.toString(), missed);
        }
        assertEquals(Set.of(), missed);
    }

    /** The frustum cull that takes no camera finds a box by a narrow frustum aimed at a corner of it. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aFrustumAimedAtAPointOfABoxFindsIt(Index kind) {
        var random = new Random(0xf7 + kind.ordinal());
        var index = kind.create(false);
        assertFrustumsFindBoxes(index, fill(index, kind.level, random, 2));
        var limited = kind.create(Mode.LIMITED, 100);
        var extents = fill(limited, kind.level, random, 2);
        assertFiledCoarser(limited, extents, kind.level);
        assertFrustumsFindBoxes(limited, extents);
    }

    /**
     * Entities filed far coarser than their number allows, so that an octree and a tetree split many levels down:
     * their split nodes hold nothing, and the answers come from the cells below. The other three indexes split no node,
     * and hold them in a few coarse cells.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void regionAndFrustumQueriesFindABoxInADeeplySplitTree(Index kind) {
        // cells 65536 wide, whose children the entities straddle; a split that would move them all to one is declined
        var level = (byte) (kind == Index.PRISM ? 1 : 5);
        var missed = new TreeSet<String>();
        // no box is filed coarser in cells this wide, so the small spanning limit has no variant here
        for (var mode : new Mode[] { Mode.DEFAULT, Mode.SPANNING }) {
            var random = new Random(0xdee9 + kind.ordinal());
            var index = kind.create(mode, 3);
            var extents = fill(index, level, random, 2);
            if (kind == Index.OCTREE || kind == Index.TETREE) {
                assertTrue(index.nodes().anyMatch(node -> node.sfcIndex().getLevel() > level + 2), "split deep");
            }
            check(index, extents, level, random, mode + ": ", missed);
            assertFrustumsFindBoxes(index, extents);
        }
        assertEquals(Set.of(), missed);
    }

    private static void assertFiledCoarser(AbstractSpatialIndex<?, LongEntityID, String> index,
                                           Map<LongEntityID, Extent> extents, byte level) {
        var boxes = extents.keySet().stream().filter(id -> extents.get(id).boxed).toList();
        assertTrue(SmallSpanLimit.spansWithin(index, boxes), "the boxes are spanned within the limit");
        assertTrue(boxes.stream().anyMatch(id -> SmallSpanLimit.filedCoarser(index, id, level)), "a box filed coarser");
    }

    private static void assertFrustumsFindBoxes(AbstractSpatialIndex<?, LongEntityID, String> index,
                                                Map<LongEntityID, Extent> extents) {
        var missed = 0;
        var tried = 0;
        for (var entry : extents.entrySet()) {
            var box = entry.getValue();
            if (!box.boxed) {
                continue;
            }
            tried++;
            var at = new Point3f(box.hiX - 2, box.hiY - 2, box.hiZ - 2);
            var frustum = Frustum3D.createPerspective(new Point3f(at.x, at.y, at.z + 3000), at, new Vector3f(0, 1, 0),
                                                      (float) Math.toRadians(1), 1, 10, 20_000);
            if (!index.frustumCullVisible(frustum).contains(entry.getKey())) {
                missed++;
            }
        }
        assertTrue(tried > 100, "boxes: " + tried);
        assertEquals(0, missed, "boxes missed of " + tried);
    }

    private static void findsAtItsFarCorner(AbstractSpatialIndex<?, LongEntityID, String> index, LongEntityID id,
                                            String context, Set<String> missed) {
        var max = index.getEntityManager().getEntityBounds(id).getMax();
        var cube = new Spatial.Cube(max.x - 200, max.y - 200, max.z - 200, 100);
        if (index.bounding(cube).noneMatch(node -> node.entityIds().contains(id))) {
            missed.add(context + ": bounding");
        }
        if (!index.entitiesInRegion(cube).contains(id)) {
            missed.add(context + ": entitiesInRegion");
        }
    }

    private static Map<LongEntityID, Extent> fill(AbstractSpatialIndex<?, LongEntityID, String> index, byte level,
                                                  Random random, int boxedEvery) {
        var extents = new LinkedHashMap<LongEntityID, Extent>();
        for (int i = 0; i < ENTITIES; i++) {
            var p = new Point3f(2000 + random.nextFloat() * 60_000, 2000 + random.nextFloat() * 60_000,
                                2000 + random.nextFloat() * 60_000);
            var id = new LongEntityID(i);
            if (boxedEvery > 0 && i % boxedEvery == 0) {
                var half = 10 + random.nextFloat() * (i % 4 == 0 ? 100 : 1500);
                var box = new EntityBounds(new Point3f(p.x - half, p.y - half, p.z - half),
                                           new Point3f(p.x + half, p.y + half, p.z + half));
                index.insert(id, p, level, "e", box);
                extents.put(id, new Extent(box.getMinX(), box.getMinY(), box.getMinZ(), box.getMaxX(), box.getMaxY(),
                                           box.getMaxZ(), true));
            } else {
                index.insert(id, p, level, "e");
                extents.put(id, new Extent(p.x, p.y, p.z, p.x, p.y, p.z, false));
            }
        }
        return extents;
    }

    @SuppressWarnings("unchecked")
    private static <Key extends SpatialKey<Key>> void check(AbstractSpatialIndex<Key, LongEntityID, String> index,
                                                            Map<LongEntityID, Extent> extents, byte arrayLevel,
                                                            Random random,
                                                            String mode, Set<String> missed) {
        var all = new ArrayList<>(extents.keySet());
        for (int query = 0; query < 200; query++) {
            // a small cube at a point of an entity's box, or a large one anywhere
            var target = extents.get(all.get(random.nextInt(all.size())));
            var low = query % 4 == 3 ? new float[] { 1000 + random.nextFloat() * 40_000,
                                                     1000 + random.nextFloat() * 40_000,
                                                     1000 + random.nextFloat() * 40_000 }
                                     : new float[] { target.hiX - 1.5f, target.hiY - 1.5f, target.hiZ - 1.5f };
            var edge = query % 4 == 3 ? 500 + random.nextFloat() * 20_000 : 3;
            var high = new float[] { low[0] + edge, low[1] + edge, low[2] + edge };
            var cube = new Spatial.Cube(low[0], low[1], low[2], edge);
            var expected = extents.entrySet().stream().filter(e -> e.getValue().meets(low, high))
                                  .map(Map.Entry::getKey).collect(Collectors.toSet());

            if (!Set.copyOf(index.entitiesInRegion(cube)).equals(expected)) {
                missed.add(mode + "entitiesInRegion");
            }
            if (!listed(index.bounding(cube).toList()).containsAll(expected)) {
                missed.add(mode + "bounding a cube");
            }
            var box = new Spatial.aabb(low[0], low[1], low[2], high[0], high[1], high[2]);
            if (!listed(index.bounding(box).toList()).containsAll(expected)) {
                missed.add(mode + "bounding a box");
            }
            var sphere = new Spatial.Sphere(low[0] + edge / 2, low[1] + edge / 2, low[2] + edge / 2, edge);
            var inSphere = extents.entrySet().stream().filter(e -> e.getValue().meets(sphere)).map(Map.Entry::getKey)
                                  .collect(Collectors.toSet());
            if (!listed(index.bounding(sphere).toList()).containsAll(inSphere)) {
                missed.add(mode + "bounding a sphere");
            }
            checkBoundedBy(index, extents, random, mode, missed);
            if ((Object) index instanceof SFCArrayIndex<?, ?> any) {
                var sfc = (SFCArrayIndex<LongEntityID, String>) any;
                // at the level the entities are filed at, and three levels coarser
                for (var level : new byte[] { arrayLevel, (byte) Math.max(0, arrayLevel - 3) }) {
                    var found = sfc.entitiesInRegionSFC(
                    new VolumeBounds(low[0], low[1], low[2], high[0], high[1], high[2]), level);
                    if (!Set.copyOf(found).equals(expected)) {
                        missed.add(mode + "entitiesInRegionSFC at " + level);
                    }
                }
            }
            if ((Object) index instanceof Tetree<?, ?> any) {
                var tetree = (Tetree<LongEntityID, String>) any;
                var found = tetree.boundingFiltered(
                new Spatial.aabt.Box(low[0], low[1], low[2], high[0], high[1], high[2])).toList();
                if (!found.stream().flatMap(n -> n.entityIds().stream()).collect(Collectors.toSet())
                          .containsAll(expected)) {
                    missed.add(mode + "boundingFiltered");
                }
            }
        }
    }

    /** A node all of whose entities are inside the volume, one of them a box, is bounded by it, whatever its cell. */
    private static <Key extends SpatialKey<Key>> void checkBoundedBy(AbstractSpatialIndex<Key, LongEntityID, String> index,
                                                                     Map<LongEntityID, Extent> extents, Random random,
                                                                     String mode, Set<String> missed) {
        var volume = largeVolume(random);
        var returned = index.boundedBy(volume.volume()).collect(Collectors.toMap(SpatialIndex.SpatialNode::sfcIndex,
                                                                                 SpatialIndex.SpatialNode::entityIds));
        var cells = new HashMap<Key, Boolean>();
        index.nodes().forEach(node -> {
            var ids = node.entityIds();
            var allInside = !ids.isEmpty() && ids.stream().allMatch(id -> extents.get(id).within(volume.holds()));
            var anyBox = ids.stream().anyMatch(id -> extents.get(id).boxed);
            if (allInside && anyBox && !returned.containsKey(node.sfcIndex())) {
                missed.add(mode + "boundedBy " + volume.volume().getClass().getSimpleName());
            }
            cells.put(node.sfcIndex(), allInside);
        });
        assertTrue(cells.keySet().containsAll(returned.keySet()));
    }

    /** A volume and, independently of it, the points it holds. */
    private record Holding(Spatial volume, Points holds) {
    }

    private interface Points {
        boolean contains(double x, double y, double z);
    }

    private static Holding largeVolume(Random random) {
        var x = 25_000 + random.nextFloat() * 10_000;
        var y = 25_000 + random.nextFloat() * 10_000;
        var z = 25_000 + random.nextFloat() * 10_000;
        var half = 12_000 + random.nextFloat() * 10_000;
        return switch (random.nextInt(4)) {
            case 0 -> new Holding(new Spatial.Cube(x - half, y - half, z - half, 2 * half), box(x, y, z, half, half));
            case 1 -> new Holding(new Spatial.Parallelepiped(x - half, y - half / 2, z - half, 2 * half, half, 2 * half),
                                  box(x, y, z, half, half / 2));
            case 2 -> new Holding(new Spatial.Sphere(x, y, z, half),
                                  (px, py, pz) -> (px - x) * (px - x) + (py - y) * (py - y) + (pz - z) * (pz - z)
                                  <= (double) half * half);
            // the regular tetrahedron on alternate corners of the cube of half-width half
            default -> new Holding(new Spatial.Tetrahedron(new Point3f(x + half, y + half, z + half),
                                                           new Point3f(x + half, y - half, z - half),
                                                           new Point3f(x - half, y + half, z - half),
                                                           new Point3f(x - half, y - half, z + half)),
                                   (px, py, pz) -> {
                                       double a = px - x, b = py - y, c = pz - z;
                                       return a + b + c >= -half && a - b - c >= -half && -a + b - c >= -half
                                       && -a - b + c >= -half;
                                   });
        };
    }

    private static Points box(float x, float y, float z, float half, float halfY) {
        return (px, py, pz) -> Math.abs(px - x) <= half && Math.abs(py - y) <= halfY && Math.abs(pz - z) <= half;
    }

    /** Two boxes in one node, each inside a sphere that does not hold the box around both. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aNodeOfBoxesInsideASphereIsBoundedThoughTheirUnionIsNot(Index kind) {
        var index = kind.create(false);
        float c = 30_000, out = 11_000;
        var first = new LongEntityID(1);
        var second = new LongEntityID(2);
        for (var entry : Map.of(first, new Point3f(c + out, c, c), second, new Point3f(c + 100, c, c + out))
                            .entrySet()) {
            var p = entry.getValue();
            index.insert(entry.getKey(), p, (byte) 0, "box",
                         new EntityBounds(new Point3f(p.x - 50, p.y - 50, p.z - 50),
                                          new Point3f(p.x + 50, p.y + 50, p.z + 50)));
        }

        var bounded = index.boundedBy(new Spatial.Sphere(c, c, c, 12_000))
                           .flatMap(node -> node.entityIds().stream())
                           .collect(Collectors.toSet());

        assertEquals(Set.of(first, second), bounded);
    }

    private static <Key extends SpatialKey<Key>> Set<LongEntityID> listed(
    List<SpatialIndex.SpatialNode<Key, LongEntityID>> nodes) {
        var ids = new HashSet<LongEntityID>();
        nodes.forEach(node -> ids.addAll(node.entityIds()));
        return ids;
    }
}
