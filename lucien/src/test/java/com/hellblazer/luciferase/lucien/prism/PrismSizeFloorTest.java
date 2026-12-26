// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The prototype rule {@code levelsPastBoxSize}, here at 0: a box is made coarser for the limit of prisms only as far as
 * the finest level whose cells are at least as wide as it is, where it takes however many prisms it reaches, at most 16.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PrismSizeFloorTest {

    private static final float WORLD = 65_536;
    /** Cells 2048 wide. */
    private static final byte  LEVEL = 5;
    private static final float CELL  = WORLD / (1 << LEVEL);
    /** Two squares an axis of the grid, two prisms a square. */
    private static final int   BOUND = 16;

    private static Prism<LongEntityID, String> index(boolean floorAtBoxSize) {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
        if (floorAtBoxSize) {
            index.levelsPastBoxSize = 0;
        }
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

    @Test
    void aSmallBoxAstrideTheMidPlanesStaysAtTheLevelAskedFor() {
        var centre = new Point3f(WORLD / 2, WORLD / 2, 1000);
        var shipped = index(false);
        var floored = index(true);

        var atRoot = box(shipped, 1, centre, 10);
        var kept = box(floored, 1, centre, 10);

        assertEquals(Set.of((byte) 0), levels(shipped, atRoot), "the limit alone takes it to the root");
        assertEquals(Set.of(LEVEL), levels(floored, kept));
        assertTrue(floored.getEntitySpanCount(kept) <= BOUND, "prisms: " + floored.getEntitySpanCount(kept));
    }

    /** The bound is reached by a box exactly a cell wide about a corner of the grid, and by no box of any size. */
    @Test
    void noBoxTakesMoreThanSixteenPrisms() {
        var index = index(true);
        var corner = box(index, 0, new Point3f(WORLD / 2, WORLD / 2, WORLD / 2), CELL / 2);
        assertEquals(BOUND, index.getEntitySpanCount(corner));

        var random = new Random(0x51);
        var most = 0;
        for (var n = 1; n <= 3000; n++) {
            var centre = new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD, random.nextFloat() * WORLD);
            // from a thousandth of a cell to eight cells, a third of them about a face of the coarsest levels
            var half = CELL * (float) Math.pow(2, random.nextFloat() * 13 - 10);
            if (n % 3 == 0) {
                centre.x = WORLD / 2;
                centre.y = WORLD / 4;
            }
            var id = box(index, n, centre, half);
            var count = index.getEntitySpanCount(id);
            most = Math.max(most, count);
            assertTrue(count <= BOUND, "box " + n + " of half-width " + half + ": " + count);
            for (var level : levels(index, id)) {
                var cell = WORLD / (1 << level);
                // no coarser than its size asks: either a finer cell would be narrower than it, or four prisms held it
                assertTrue(count <= Prism.MOST_PRISMS_PER_BOX || level == LEVEL || cell / 2 < 2 * half,
                           "box " + n + " of half-width " + half + " in " + count + " prisms at level " + level);
            }
        }
        assertTrue(most > Prism.MOST_PRISMS_PER_BOX, "some box took more than the limit: " + most);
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

    /** What an entity query reports is the same by either rule. */
    @Test
    void theEntityQueriesAnswerAsUnderTheShippedRule() {
        var shipped = index(false);
        var floored = index(true);
        var random = new Random(0x52);
        for (var n = 0; n < 600; n++) {
            var centre = new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD, random.nextFloat() * WORLD);
            var half = 1 + random.nextFloat() * 1500;
            if (n % 2 == 0) {
                centre.x = WORLD / 2 + (2 * random.nextFloat() - 1) * half;
                centre.y = WORLD / 2 + (2 * random.nextFloat() - 1) * half;
            }
            box(shipped, n, centre, half);
            box(floored, n, centre, half);
        }
        var found = 0;
        for (var q = 0; q < 200; q++) {
            var at = new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD, random.nextFloat() * WORLD);
            if (q % 2 == 0) {
                at.x = WORLD / 2;
                at.y = WORLD / 2;
            }
            var region = new Spatial.Cube(at.x, at.y, at.z, 4000);
            var expected = new HashSet<>(shipped.entitiesInRegion(region));
            assertEquals(expected, new HashSet<>(floored.entitiesInRegion(region)), "region " + q);
            found += expected.size();

            var eye = new Point3f(at.x, at.y, at.z + 20_000);
            var frustum = Frustum3D.createPerspective(eye, at, new Vector3f(0, 1, 0), 0.2f, 1, 1, 100_000);
            assertEquals(shipped.frustumCullVisible(frustum, eye).stream().map(r -> r.entityId()).toList(),
                         floored.frustumCullVisible(frustum, eye).stream().map(r -> r.entityId()).toList(),
                         "frustum " + q);
            var origin = new Point3f(at.x, at.y, 0);
            var ray = new Ray3D(origin, new Vector3f(0.1f, 0.05f, 1));
            assertEquals(hits(shipped, ray), hits(floored, ray), "ray " + q);
            assertEquals(shipped.kNearestNeighbors(at, 8, Float.MAX_VALUE),
                         floored.kNearestNeighbors(at, 8, Float.MAX_VALUE), "k-nearest " + q);
            var id = new LongEntityID(random.nextInt(600));
            assertEquals(shipped.findCollisions(id).size(), floored.findCollisions(id).size(), "collisions " + q);
        }
        assertTrue(found > 500, "the regions hold entities: " + found);
    }
}
