// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a box is filed: in the finest level, the one asked for or coarser, at which it takes at most
 * {@link Prism#MOST_PRISMS_PER_BOX} prisms, but no coarser than {@link Prism#LEVELS_PAST_BOX_SIZE} levels past its size
 * level (the finest, up to the one asked for, whose cells are at least as wide as the box). At that floor it takes the
 * prisms it reaches, at most {@link Prism#MOST_PRISMS_AT_THE_FLOOR}. Without the floor, a box that crosses the middle of
 * the world in x and y is filed in the root prisms, however small it is.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PrismSizeFloorTest {

    private static final float WORLD = 65_536;
    /** Cells 2048 wide. */
    private static final byte  LEVEL = 5;
    private static final float CELL  = WORLD / (1 << LEVEL);

    private static Prism<LongEntityID, String> index(float world) {
        return new Prism<>(new SequentialLongIDGenerator(), world, 21);
    }

    /** As {@link #index}, filing by the limit of prisms alone. */
    private static Prism<LongEntityID, String> withoutTheFloor(float world) {
        var index = index(world);
        index.levelsPastBoxSize = Integer.MAX_VALUE;
        return index;
    }

    private static LongEntityID box(Prism<LongEntityID, String> index, long n, Point3f centre, float half) {
        var id = new LongEntityID(n);
        index.insert(id, centre, LEVEL, "box", new EntityBounds(centre, half, half, half));
        return id;
    }

    private static Set<Byte> levels(Prism<LongEntityID, String> index, LongEntityID id) {
        var levels = new HashSet<Byte>();
        index.getEntityLocations(id).forEach(key -> levels.add(key.getLevel()));
        return levels;
    }

    /** The finest level a box of the half-width about {@code centre} may be filed at by its size, less the two. */
    private static int floorOf(float world, Point3f centre, float half) {
        var widest = 0.0;
        for (var at : new float[] { centre.x, centre.y, centre.z }) {
            widest = Math.max(widest, Math.min(at + half, world) - Math.max(at - half, 0));
        }
        var level = (int) LEVEL;
        while (level > 0 && (double) world / (1 << level) < widest) {
            level--;
        }
        return level - 2;
    }

    /** Give the index a spanning policy that lets one entity span {@code cells}; {@code Prism} takes no policy. */
    private static Prism<LongEntityID, String> limitedTo(Prism<LongEntityID, String> index, int cells) {
        var policy = new EntitySpanningPolicy(EntitySpanningPolicy.SpanningStrategy.SPAN_TO_OVERLAPPING, true, 0.0f,
                                              EntitySpanningPolicy.SpanningOptimization.BALANCED, cells, false, 0.8f);
        try {
            var field = AbstractSpatialIndex.class.getDeclaredField("spanningPolicy");
            field.setAccessible(true);
            field.set(index, policy);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return index;
    }

    /**
     * A box about a corner of the grid meets eight squares and twelve prisms, not sixteen: a spanning limit of twelve
     * holds it at its floor level, and one of eleven does not.
     */
    @ParameterizedTest
    @ValueSource(ints = { 11, 12, 15, 16 })
    void theSpanningLimitIsComparedWithThePrismsTheBoxReaches(int limit) {
        var index = limitedTo(index(1024), limit);
        var centre = new Point3f(512, 256, 512);
        var id = new LongEntityID(1);

        index.insert(id, centre, (byte) 10, "box", new EntityBounds(centre, 1, 1, 1));

        // cells 2 wide hold the box, so its floor is the level of cells 8 wide; cells 512 wide leave y uncut
        if (limit >= 12) {
            assertEquals(Set.of((byte) 7), levels(index, id));
            assertEquals(12, index.getEntitySpanCount(id));
        } else {
            assertEquals(Set.of((byte) 1), levels(index, id));
        }
    }

    @ParameterizedTest
    @ValueSource(floats = { 10, 600, 1500 })
    void aBoxAstrideTheMidPlanesStopsTwoLevelsPastItsSizeLevel(float half) {
        var centre = new Point3f(WORLD / 2, WORLD / 2, 10_000);
        var plain = withoutTheFloor(WORLD);
        var index = index(WORLD);

        var atRoot = box(plain, 1, centre, half);
        var kept = box(index, 1, centre, half);

        assertEquals(Set.of((byte) 0), levels(plain, atRoot), "the limit alone takes it to the root");
        // cells 2048 wide hold a box of width 20 or 1200, cells 4096 wide one of 3000
        var size = half > CELL / 2 ? LEVEL - 1 : LEVEL;
        assertEquals(Set.of((byte) (size - 2)), levels(index, kept));
        assertEquals(6, index.getEntitySpanCount(kept), "the six prisms about the middle of the world");
    }

    @Test
    void boxesAboutTheCentralAxisAreNotAllFiledAtTheRoot() {
        var index = index(WORLD);
        var plain = withoutTheFloor(WORLD);
        var random = new Random(0x53);
        for (var n = 0; n < 500; n++) {
            var half = 1 + random.nextFloat() * 999;
            var centre = new Point3f(WORLD / 2 + (random.nextFloat() - 0.5f) * half,
                                     WORLD / 2 + (random.nextFloat() - 0.5f) * half,
                                     half + random.nextFloat() * (WORLD - 2 * half));
            box(index, n, centre, half);
            box(plain, n, centre, half);
        }

        assertEquals(2, plain.nodeCount(), "without the floor every box is in the two root prisms");
        for (var n = 0; n < 500; n++) {
            assertEquals(Set.of((byte) (LEVEL - 2)), levels(index, new LongEntityID(n)), "box " + n);
        }
        // six prisms about the axis in each of the eight layers of level 3
        assertEquals(48, index.nodeCount());
    }

    /**
     * The bound is reached by a box about a corner of the grid at its floor level, and passed by no box. A box there is
     * at most a quarter of a cell wide, which leaves six prisms of a layer of cells and two layers.
     */
    @ParameterizedTest
    @ValueSource(floats = { WORLD, 10_000 })
    void noBoxTakesMorePrismsThanTheBound(float world) {
        var index = index(world);
        var cell = world / (1 << LEVEL);
        var corner = box(index, 0, new Point3f(world / 2, world / 2, world / 2), cell / 4);
        assertEquals(Prism.MOST_PRISMS_AT_THE_FLOOR, index.getEntitySpanCount(corner));

        var random = new Random(0x51);
        var most = 0;
        var atTheFloorOverTheLimit = 0;
        for (var n = 1; n <= 3000; n++) {
            var centre = new Point3f(random.nextFloat() * world, random.nextFloat() * world, random.nextFloat() * world);
            // from a thousandth of a cell to eight cells, a third of them about a face of the coarsest levels
            var half = cell * (float) Math.pow(2, random.nextFloat() * 13 - 10);
            if (n % 3 == 0) {
                centre.x = world / 2;
                centre.y = world / 4;
            }
            var id = box(index, n, centre, half);
            var count = index.getEntitySpanCount(id);
            most = Math.max(most, count);
            var floor = floorOf(world, centre, half);
            var where = "box " + n + " of half-width " + half + ", floor " + floor + ": " + count;
            assertTrue(levels(index, id).stream().allMatch(level -> level >= floor), where + " " + levels(index, id));
            if (count > Prism.MOST_PRISMS_PER_BOX) {
                assertEquals(Set.of((byte) floor), levels(index, id), where);
                assertTrue(count <= Prism.MOST_PRISMS_AT_THE_FLOOR, where);
                atTheFloorOverTheLimit++;
            }
        }
        assertEquals(Prism.MOST_PRISMS_AT_THE_FLOOR, most);
        assertTrue(atTheFloorOverTheLimit > 100, "boxes over the limit at their floor: " + atTheFloorOverTheLimit);
    }

    /** A lookup reports a box in more prisms than the limit at the level asked for and at the level it is filed at. */
    @Test
    void aLookupFindsABoxFiledAtTheFloor() {
        var index = index(WORLD);
        var centre = new Point3f(WORLD / 2, WORLD / 2, WORLD / 2);
        var half = CELL / 4;
        var id = box(index, 7, centre, half);
        var floor = (byte) (LEVEL - 2);
        assertEquals(Set.of(floor), levels(index, id));
        assertTrue(index.getEntitySpanCount(id) > Prism.MOST_PRISMS_PER_BOX);

        var random = new Random(0x54);
        for (var n = 0; n < 500; n++) {
            var inside = new Point3f(centre.x + (2 * random.nextFloat() - 1) * 0.999f * half,
                                     centre.y + (2 * random.nextFloat() - 1) * 0.999f * half,
                                     centre.z + (2 * random.nextFloat() - 1) * 0.999f * half);
            assertTrue(index.lookup(inside, LEVEL).contains(id), "at the level asked for, " + inside);
            assertTrue(index.lookup(inside, floor).contains(id), "at the level it is filed at, " + inside);
        }
        assertTrue(index.lookup(new Point3f(centre.x, centre.y, centre.z), LEVEL).contains(id), "at its centre");

        index.removeEntity(id);
        assertFalse(index.lookup(centre, LEVEL).contains(id));
        assertFalse(index.lookup(centre, floor).contains(id));
        assertEquals(0, index.nodeCount());
    }

    /** A spanning policy that lets one entity span fewer prisms than the floor would give still has the last word. */
    @Test
    void aSpanningPolicyLimitStillWins() {
        var index = SmallSpanLimit.apply(index(WORLD));

        var id = box(index, 1, new Point3f(WORLD / 2, WORLD / 2, 10_000), 10);

        assertEquals(Set.of((byte) 0), levels(index, id));
        assertTrue(index.getEntitySpanCount(id) <= SmallSpanLimit.CELLS);
    }

    /**
     * The entities a ray hits and how far each is. Hits at one distance come in the order the walk found them, which
     * follows the filing, so the list itself is not compared.
     */
    private static Map<LongEntityID, Float> hits(Prism<LongEntityID, String> index, Ray3D ray) {
        var hits = new HashMap<LongEntityID, Float>();
        index.rayIntersectAll(ray).forEach(hit -> hits.put(hit.entityId(), hit.distance()));
        return hits;
    }

    private static Set<LongEntityID> cut(Prism<LongEntityID, String> index, Plane3D plane) {
        var cut = new HashSet<LongEntityID>();
        index.planeIntersectAll(plane).forEach(hit -> cut.add(hit.entityId()));
        return cut;
    }

    /** What an entity query reports does not depend on the floor. */
    @Test
    void theEntityQueriesAnswerAsWithoutTheFloor() {
        var plain = withoutTheFloor(WORLD);
        var index = index(WORLD);
        var random = new Random(0x52);
        for (var n = 0; n < 600; n++) {
            var centre = new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD, random.nextFloat() * WORLD);
            var half = 1 + random.nextFloat() * 1500;
            if (n % 2 == 0) {
                centre.x = WORLD / 2 + (2 * random.nextFloat() - 1) * half;
                centre.y = WORLD / 2 + (2 * random.nextFloat() - 1) * half;
            }
            box(plain, n, centre, half);
            box(index, n, centre, half);
        }
        assertTrue(index.nodeCount() > plain.nodeCount(), "the floor files these boxes differently");
        var found = 0;
        var planeHits = 0;
        for (var q = 0; q < 200; q++) {
            var at = new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD, random.nextFloat() * WORLD);
            if (q % 2 == 0) {
                at.x = WORLD / 2;
                at.y = WORLD / 2;
            }
            var region = new Spatial.Cube(at.x, at.y, at.z, 4000);
            var expected = new HashSet<>(plain.entitiesInRegion(region));
            assertEquals(expected, new HashSet<>(index.entitiesInRegion(region)), "region " + q);
            found += expected.size();

            var eye = new Point3f(at.x, at.y, at.z + 20_000);
            var frustum = Frustum3D.createPerspective(eye, at, new Vector3f(0, 1, 0), 0.2f, 1, 1, 100_000);
            assertEquals(plain.frustumCullVisible(frustum, eye).stream().map(r -> r.entityId()).toList(),
                         index.frustumCullVisible(frustum, eye).stream().map(r -> r.entityId()).toList(),
                         "frustum " + q);
            var ray = new Ray3D(new Point3f(at.x, at.y, 0), new Vector3f(0.1f, 0.05f, 1));
            assertEquals(hits(plain, ray), hits(index, ray), "ray " + q);
            var plane = Plane3D.fromPointAndNormal(at, new Vector3f(1, 0.3f, 0.2f));
            var across = cut(plain, plane);
            assertEquals(across, cut(index, plane), "plane " + q);
            planeHits += across.size();
            assertEquals(plain.kNearestNeighbors(at, 8, Float.MAX_VALUE),
                         index.kNearestNeighbors(at, 8, Float.MAX_VALUE), "k-nearest " + q);
            var id = new LongEntityID(random.nextInt(600));
            assertEquals(partners(plain, id), partners(index, id), "collisions " + q);
        }
        assertTrue(found > 500, "the regions hold entities: " + found);
        assertTrue(planeHits > 500, "the planes cut entities: " + planeHits);
    }

    private static List<String> partners(Prism<LongEntityID, String> index, LongEntityID id) {
        return index.findCollisions(id)
                    .stream()
                    .map(pair -> Math.min(pair.entityId1().getValue(), pair.entityId2().getValue()) + ","
                    + Math.max(pair.entityId1().getValue(), pair.entityId2().getValue()))
                    .sorted()
                    .toList();
    }
}
