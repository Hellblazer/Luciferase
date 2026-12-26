// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code findInTriangularRegion}, {@code findInVerticalLayer} and {@code findInTriangularPrism} answer by what an entity
 * occupies, its box or, without bounds, its position, so their answers are a scan's at every limit on the prisms one box
 * is made coarser to fit in. The region is closed: what only touches it is in it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PrismRegionQueryOracleTest {

    private static final float WORLD = 8.0f;

    private record Occupied(Point3f min, Point3f max) {
    }

    private record Region(Triangle triangle, float minZ, float maxZ) {
    }

    private final Map<LongEntityID, Occupied> entities = new HashMap<>();

    private Prism<LongEntityID, String> create(int limit) {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
        index.mostPrismsPerBox = limit;
        return index;
    }

    private LongEntityID point(Prism<LongEntityID, String> index, Point3f position, int level) {
        var id = index.insert(position, (byte) level, "point");
        entities.put(id, new Occupied(position, position));
        return id;
    }

    private LongEntityID box(Prism<LongEntityID, String> index, Point3f min, Point3f max, int level) {
        var id = new LongEntityID(1_000_000L + entities.size());
        // inserted at the centre, or the nearest point of the world to it
        var centre = new Point3f(inside((min.x + max.x) / 2), inside((min.y + max.y) / 2), inside((min.z + max.z) / 2));
        index.insert(id, centre, (byte) level, "box", new EntityBounds(min, max));
        entities.put(id, new Occupied(min, max));
        return id;
    }

    private static float inside(float coordinate) {
        return Math.max(0, Math.min(Math.nextDown(WORLD), coordinate));
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 4, 8, 16 })
    void triangularRegionReportsWhatAScanOfTheEntitiesReports(int limit) {
        compare(limit, (index, region) -> index.findInTriangularRegion(region.triangle, region.minZ, region.maxZ),
                (region, occupied) -> meetsLayer(occupied, region) && meetsTriangle(occupied, region.triangle));
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 4, 8, 16 })
    void verticalLayerReportsWhatAScanOfTheEntitiesReports(int limit) {
        compare(limit, (index, region) -> index.findInVerticalLayer(region.minZ, region.maxZ),
                (region, occupied) -> meetsLayer(occupied, region));
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 4, 8, 16 })
    void triangularPrismReportsWhatAScanOfTheEntitiesReports(int limit) {
        compare(limit, (index, region) -> index.findInTriangularPrism(region.triangle, region.minZ, region.maxZ),
                (region, occupied) -> meetsLayer(occupied, region) && meetsTriangle(occupied, region.triangle));
    }

    private void compare(int limit, BiFunction<Prism<LongEntityID, String>, Region, Set<LongEntityID>> query,
                         BiPredicate<Region, Occupied> meets) {
        var random = new Random(20_261_225L);
        var index = create(limit);
        var levels = new HashMap<LongEntityID, Integer>();
        var halves = new float[] { 0.005f, 0.2f, 0.9f };
        for (int i = 0; i < 200; i++) {
            var at = new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD, random.nextFloat() * WORLD);
            var level = 3 + random.nextInt(6);
            if (i % 4 == 0) {
                point(index, at, level);
                continue;
            }
            var hx = halves[random.nextInt(halves.length)];
            var hy = halves[random.nextInt(halves.length)];
            var hz = halves[random.nextInt(halves.length)];
            // some boxes reach out of the world, which the queries' regions do too
            levels.put(box(index, new Point3f(at.x - hx, at.y - hy, at.z - hz),
                           new Point3f(at.x + hx, at.y + hy, at.z + hz), level), level);
        }
        // and some about the middle of the world on every axis, which the limit alone would take to the root
        for (int i = 1; i <= 4; i++) {
            var half = 0.01f * i;
            levels.put(box(index, new Point3f(4 - half, 4 - half, 4 - half), new Point3f(4 + half, 4 + half, 4 + half),
                           6), 6);
        }
        var coarser = levels.entrySet()
                            .stream()
                            .filter(e -> index.getEntityLocations(e.getKey())
                                              .stream()
                                              .allMatch(key -> key.getLevel() < e.getValue()))
                            .count();
        assertTrue(coarser > 0, "no box is filed coarser at limit " + limit);
        // and the limit asked for is the one the index filed by: a box takes prisms in twos, up to it, except at the
        // floor two levels past its size level, where it takes what it reaches
        var mostWithin = 0;
        var overAtTheFloor = 0;
        for (var box : levels.entrySet()) {
            var count = index.getEntitySpanCount(box.getKey());
            var floor = floorLevel(entities.get(box.getKey()), box.getValue());
            if (index.getEntityLocations(box.getKey()).stream().anyMatch(key -> key.getLevel() > floor)) {
                assertTrue(count <= limit, "above its floor a box keeps the limit " + limit + ": " + count);
                mostWithin = Math.max(mostWithin, count);
            } else if (count > limit) {
                assertTrue(index.getEntityLocations(box.getKey()).stream().allMatch(key -> key.getLevel() == floor),
                           "over the limit " + limit + " only at the floor");
                assertTrue(count <= Prism.MOST_PRISMS_AT_THE_FLOOR, "prisms at the floor: " + count);
                overAtTheFloor++;
            }
        }
        assertTrue(mostWithin > limit / 2, "the most prisms a box above its floor took at limit " + limit + ": "
        + mostWithin);
        // the floor takes at most twelve, so a limit above that never meets it
        assertEquals(limit < Prism.MOST_PRISMS_AT_THE_FLOOR, overAtTheFloor > 0,
                     "boxes over the limit " + limit + " at their floor: " + overAtTheFloor);

        var wrong = new ArrayList<String>();
        var reported = 0;
        var lengths = new float[] { 0, 0.1f, 1, 3 };
        for (int q = 0; q < 300; q++) {
            var triangle = Triangle.fromWorldCoordinates(random.nextFloat(), random.nextFloat(), random.nextInt(7));
            var minZ = random.nextFloat() * (WORLD + 2) - 1;
            var region = new Region(triangle, minZ, minZ + lengths[random.nextInt(lengths.length)]);
            var expected = new HashSet<LongEntityID>();
            entities.forEach((id, occupied) -> {
                if (meets.test(region, occupied)) {
                    expected.add(id);
                }
            });
            reported += expected.size();
            var found = query.apply(index, region);
            if (!found.equals(expected)) {
                var surplus = new HashSet<>(found);
                surplus.removeAll(expected);
                var missed = new HashSet<>(expected);
                missed.removeAll(found);
                wrong.add("query " + q + ": " + surplus.size() + " too many, " + missed.size() + " missed");
            }
        }
        assertTrue(reported > 500, "the regions hold entities: " + reported);
        assertEquals(List.of(), wrong.subList(0, Math.min(5, wrong.size())),
                     wrong.size() + " of 300 queries differ from the scan at limit " + limit);
    }

    /** Two levels past the finest level, up to {@code asked}, whose cells are at least as wide as the box. */
    private static int floorLevel(Occupied box, int asked) {
        var widest = 0.0;
        widest = Math.max(widest, Math.min(box.max.x, WORLD) - Math.max(box.min.x, 0));
        widest = Math.max(widest, Math.min(box.max.y, WORLD) - Math.max(box.min.y, 0));
        widest = Math.max(widest, Math.min(box.max.z, WORLD) - Math.max(box.min.z, 0));
        var level = asked;
        while (level > 0 && (double) WORLD / (1 << level) < widest) {
            level--;
        }
        return level - 2;
    }

    /** The findIn queries read the entities under the index's read lock: while a writer holds it, they wait. */
    @Test
    void aFindInQueryWaitsForAWriter() throws InterruptedException {
        var index = new Watched();
        var id = index.insert(new Point3f(1, 1, 1), (byte) 5, "point");
        var lock = index.readWriteLock();
        var found = new AtomicReference<Set<LongEntityID>>();
        var reader = new Thread(() -> found.set(index.findInVerticalLayer(0, WORLD)));

        lock.writeLock().lock();
        try {
            reader.start();
            // either the query queues for the lock, or it is done without it
            while (!lock.hasQueuedThread(reader) && reader.isAlive() && !Thread.currentThread().isInterrupted()) {
                Thread.onSpinWait();
            }
            assertTrue(lock.hasQueuedThread(reader), "the query waits for the lock");
        } finally {
            lock.writeLock().unlock();
        }
        reader.join();

        assertEquals(Set.of(id), found.get());
    }

    /** A Prism that shows the test its lock. */
    private static final class Watched extends Prism<LongEntityID, String> {
        private Watched() {
            super(new SequentialLongIDGenerator(), WORLD, 21);
        }

        private ReentrantReadWriteLock readWriteLock() {
            return (ReentrantReadWriteLock) lock;
        }
    }

    @Test
    void whatOnlyTouchesTheRegionIsInIt() {
        var index = create(Prism.MOST_PRISMS_PER_BOX);
        // the lower-right triangle (0,0) (4,0) (4,4), between z = 2 and z = 3
        var triangle = new Triangle(1, 0, 0, 0);
        var past4 = Math.nextUp(4.0f);
        var past3 = Math.nextUp(3.0f);
        var past2 = Math.nextUp(2.0f);

        var xFace = box(index, new Point3f(4, 1, 2), new Point3f(5, 2, 3), 4);
        var xPast = box(index, new Point3f(past4, 1, 2), new Point3f(5, 2, 3), 4);
        var diagonal = box(index, new Point3f(1, 2, 2), new Point3f(2, 3, 3), 4);
        var diagonalPast = box(index, new Point3f(1, past2, 2), new Point3f(2, 3, 3), 4);
        var zFace = box(index, new Point3f(2, 1, 3), new Point3f(3, 1.5f, 4), 4);
        var zPast = box(index, new Point3f(2, 1, past3), new Point3f(3, 1.5f, 4), 4);
        var onXFace = point(index, new Point3f(4, 1, 2), 5);
        var onDiagonal = point(index, new Point3f(2, 2, 2.5f), 5);
        var offDiagonal = point(index, new Point3f(2, past2, 2.5f), 5);
        var onZFace = point(index, new Point3f(2, 1, 3), 5);
        var pastZFace = point(index, new Point3f(2, 1, past3), 5);

        var inPrism = Set.of(xFace, diagonal, zFace, onXFace, onDiagonal, onZFace);
        assertEquals(inPrism, index.findInTriangularRegion(triangle, 2, 3));
        assertEquals(inPrism, index.findInTriangularPrism(triangle, 2, 3));
        assertEquals(Set.of(xFace, xPast, diagonal, diagonalPast, zFace, onXFace, onDiagonal, offDiagonal, onZFace),
                     index.findInVerticalLayer(2, 3));
        assertTrue(!index.findInVerticalLayer(2, 3).contains(zPast) && !index.findInVerticalLayer(2, 3)
                                                                             .contains(pastZFace));
        // a range whose ends are the wrong way round holds nothing
        assertEquals(Set.of(), index.findInVerticalLayer(3, 2));
        assertEquals(Set.of(), index.findInTriangularRegion(triangle, 3, 2));

        // a box reaches a region that lies wholly outside the world, where no prism is
        var below = box(index, new Point3f(2, 0.5f, -2), new Point3f(3, 1, 1), 4);
        assertEquals(Set.of(below), index.findInVerticalLayer(-3, -1));
        assertEquals(Set.of(below), index.findInTriangularRegion(triangle, -3, -1));
    }

    private static boolean meetsLayer(Occupied occupied, Region region) {
        return occupied.min.z <= region.maxZ && occupied.max.z >= region.minZ;
    }

    /** Cut the entity's rectangle by each side of the triangle in turn: what is left, a point or more, is the meeting. */
    private static boolean meetsTriangle(Occupied occupied, Triangle triangle) {
        var vertices = triangle.getVertices();
        List<double[]> left = new ArrayList<>(List.of(new double[] { occupied.min.x, occupied.min.y },
                                                      new double[] { occupied.max.x, occupied.min.y },
                                                      new double[] { occupied.max.x, occupied.max.y },
                                                      new double[] { occupied.min.x, occupied.max.y }));
        for (int edge = 0; edge < 3 && !left.isEmpty(); edge++) {
            var from = vertices[edge];
            var to = vertices[(edge + 1) % 3];
            var opposite = vertices[(edge + 2) % 3];
            var inward = Math.signum(side(from, to, opposite[0] * WORLD, opposite[1] * WORLD));
            var next = new ArrayList<double[]>();
            for (int i = 0; i < left.size(); i++) {
                var a = left.get(i);
                var b = left.get((i + 1) % left.size());
                var atA = inward * side(from, to, a[0], a[1]);
                var atB = inward * side(from, to, b[0], b[1]);
                if (atA >= 0) {
                    next.add(a);
                }
                if ((atA > 0 && atB < 0) || (atA < 0 && atB > 0)) {
                    var t = atA / (atA - atB);
                    next.add(new double[] { a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1]) });
                }
            }
            left = next;
        }
        return !left.isEmpty();
    }

    private static double side(float[] from, float[] to, double x, double y) {
        double fromX = from[0] * (double) WORLD;
        double fromY = from[1] * (double) WORLD;
        return (to[0] * (double) WORLD - fromX) * (y - fromY) - (to[1] * (double) WORLD - fromY) * (x - fromX);
    }
}
