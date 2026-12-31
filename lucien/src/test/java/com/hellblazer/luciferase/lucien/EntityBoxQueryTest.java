// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AbstractSpatialIndex#nearestEntity} and {@link AbstractSpatialIndex#visitEntitiesIn} against brute force over
 * the entities, on all five indexes.
 */
@Timeout(60)
class EntityBoxQueryTest {

    private static final byte LEVEL = IndexKind.LEVEL;

    /** What the reference knows of an entity: where it is, its box if it has one, and its triangle if it is one. */
    private record Thing(Point3f position, EntityBounds bounds, Point3f[] triangle) {

        double distance(Point3f query) {
            if (triangle != null) {
                return TriangleDistance.of(query, triangle[0], triangle[1], triangle[2]);
            }
            if (bounds == null) {
                return query.distance(position); // in float, as k-NN measures
            }
            var dx = Math.max(Math.max((double) bounds.getMinX() - query.x, (double) query.x - bounds.getMaxX()), 0);
            var dy = Math.max(Math.max((double) bounds.getMinY() - query.y, (double) query.y - bounds.getMaxY()), 0);
            var dz = Math.max(Math.max((double) bounds.getMinZ() - query.z, (double) query.z - bounds.getMaxZ()), 0);
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        boolean meets(VolumeBounds region) {
            var box = bounds != null ? bounds : EntityBounds.point(position);
            return box.getMinX() <= region.maxX() && box.getMaxX() >= region.minX() && box.getMinY() <= region.maxY()
            && box.getMaxY() >= region.minY() && box.getMinZ() <= region.maxZ() && box.getMaxZ() >= region.minZ();
        }
    }

    /** An index and what is in it. */
    private static final class World {
        private final AbstractSpatialIndex<?, LongEntityID, String> index;
        private final Map<LongEntityID, Thing>                      things = new HashMap<>();

        private World(IndexKind kind) {
            index = kind.create(new SequentialLongIDGenerator(), () -> {
            });
        }

        private LongEntityID add(long number, Thing thing, byte level) {
            var id = new LongEntityID(number);
            if (thing.bounds == null) {
                index.insert(id, thing.position, level, "e" + number);
            } else {
                index.insert(id, thing.position, level, "e" + number, thing.bounds);
            }
            things.put(id, thing);
            return id;
        }

        /**
         * Points, boxes within their cells, boxes reaching well out of them and long triangles, each about a quarter of
         * the whole, half of them crowded together and half spread.
         */
        private World filled(long seed, int count) {
            var random = new Random(seed);
            var positions = IndexKind.positions(seed, count);
            for (var i = 0; i < count; i++) {
                var at = new Point3f(positions.get(i));
                at.add(new Point3f(20_000, 20_000, 20_000));
                add(i, thing(random, at, i % 8 / 2), LEVEL);
            }
            return this;
        }

        private static Thing thing(Random random, Point3f at, int sort) {
            return switch (sort) {
                case 0 -> new Thing(at, null, null);
                case 1 -> box(random, at, 10, 400);
                case 2 -> box(random, at, 1_500, 4_000);
                default -> {
                    var triangle = new Point3f[3];
                    for (var corner = 0; corner < 3; corner++) {
                        triangle[corner] = new Point3f(at.x + random.nextInt(9_000) - 4_500,
                                                       at.y + random.nextInt(9_000) - 4_500,
                                                       at.z + random.nextInt(300) - 150);
                    }
                    var bounds = bounds(triangle);
                    yield new Thing(bounds.getCenter(), bounds, triangle);
                }
            };
        }

        private static Thing box(Random random, Point3f at, int least, int most) {
            var half = new Point3f(least + random.nextInt(most - least), least + random.nextInt(most - least),
                                   least + random.nextInt(most - least));
            var low = new Point3f(at);
            low.sub(half);
            var high = new Point3f(at);
            high.add(half);
            return new Thing(at, new EntityBounds(low, high), null);
        }

        private static EntityBounds bounds(Point3f[] triangle) {
            var low = new Point3f(triangle[0]);
            var high = new Point3f(triangle[0]);
            for (var corner : triangle) {
                low.set(Math.min(low.x, corner.x), Math.min(low.y, corner.y), Math.min(low.z, corner.z));
                high.set(Math.max(high.x, corner.x), Math.max(high.y, corner.y), Math.max(high.z, corner.z));
            }
            return new EntityBounds(low, high);
        }

        private AbstractSpatialIndex.NearestEntity<LongEntityID, String> expected(Point3f query, double maxDistance) {
            LongEntityID best = null;
            var found = Double.POSITIVE_INFINITY;
            for (var entry : things.entrySet()) {
                var here = entry.getValue().distance(query);
                if (here <= maxDistance && (best == null || here < found
                                            || here == found && entry.getKey().compareTo(best) < 0)) {
                    best = entry.getKey();
                    found = here;
                }
            }
            return best == null ? null
                                : new AbstractSpatialIndex.NearestEntity<>(best, "e" + best.getValue(), found);
        }

        private AbstractSpatialIndex.NearestEntity<LongEntityID, String> nearest(Point3f query, double maxDistance) {
            return index.nearestEntity(query, maxDistance, (id, content) -> {
                assertEquals("e" + id.getValue(), content, "the content of " + id);
                return things.get(id).distance(query);
            }).orElse(null);
        }

        private void agrees(Point3f query, double maxDistance) {
            assertEquals(expected(query, maxDistance), nearest(query, maxDistance),
                         "nearest to " + query + " within " + maxDistance);
        }

        private Set<LongEntityID> visited(VolumeBounds region) {
            var visited = new ArrayList<LongEntityID>();
            assertTrue(index.visitEntitiesIn(region, (id, content) -> {
                assertEquals("e" + id.getValue(), content, "the content of " + id);
                visited.add(id);
                return true;
            }));
            var once = new HashSet<>(visited);
            assertEquals(once.size(), visited.size(), "each entity once in " + region);
            return once;
        }

        private Set<LongEntityID> meeting(VolumeBounds region) {
            var meeting = new HashSet<LongEntityID>();
            things.forEach((id, thing) -> {
                if (thing.meets(region)) {
                    meeting.add(id);
                }
            });
            return meeting;
        }
    }

    private static Point3f anywhere(Random random) {
        var scale = random.nextInt(3) == 0 ? 600_000 : 30_000;
        var origin = scale == 600_000 ? 0 : 200_000 + random.nextInt(2) * 20_000;
        return new Point3f(origin + random.nextInt(scale), origin + random.nextInt(scale),
                           origin + random.nextInt(scale));
    }

    private static VolumeBounds region(Point3f low, float x, float y, float z) {
        return new VolumeBounds(low.x, low.y, low.z, low.x + x, low.y + y, low.z + z);
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void theVisitorMeetsWhatBruteForceMeets(IndexKind kind) {
        var world = new World(kind).filled(17, 800);
        var random = new Random(18);
        var met = 0;
        for (var i = 0; i < 300; i++) {
            var side = i % 3 == 0 ? 200_000 : i % 3 == 1 ? 8_000 : 500;
            var region = region(anywhere(random), random.nextInt(side), random.nextInt(side), random.nextInt(side));
            var expected = world.meeting(region);
            met += expected.size();
            assertEquals(expected, world.visited(region), () -> "region " + region);
        }
        assertTrue(met > 1_000, "the regions meet enough to tell: " + met);
        // closed: a region that only touches a box, or is a single point of it, meets it
        world.things.forEach((id, thing) -> {
            var box = thing.bounds != null ? thing.bounds : EntityBounds.point(thing.position);
            var corner = new VolumeBounds(box.getMaxX(), box.getMaxY(), box.getMaxZ(), box.getMaxX(), box.getMaxY(),
                                          box.getMaxZ());
            assertTrue(world.visited(corner).contains(id), "the far corner of " + id);
        });
        // a region past the domain, and one without sides
        var beyond = new VolumeBounds(3_000_000, 3_000_000, 3_000_000, 4_000_000, 4_000_000, 4_000_000);
        assertEquals(Set.of(), world.visited(beyond));
        var all = new VolumeBounds(0, 0, 0, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY);
        assertEquals(world.things.keySet(), world.visited(all));
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void theNearestIsBruteForces(IndexKind kind) {
        var world = new World(kind).filled(23, 800);
        var random = new Random(24);
        var none = 0;
        for (var i = 0; i < 400; i++) {
            var query = anywhere(random);
            if (i % 7 == 0) { // past the far side of the coordinate domain
                query.add(new Point3f(2_500_000, random.nextInt(1_000), 2_500_000));
            }
            var maxDistance = i % 4 == 0 ? random.nextInt(3_000) : Double.POSITIVE_INFINITY;
            world.agrees(query, maxDistance);
            none += world.expected(query, maxDistance) == null ? 1 : 0;
        }
        assertTrue(none > 0 && none < 100, "queries with no answer as well as with one: " + none);
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aPointBeforeTheDomainIsAnsweredWhereTheIndexTakesOne(IndexKind kind) {
        var world = new World(kind).filled(29, 200);
        var query = new Point3f(-50_000, 10_000, -3);
        var region = new VolumeBounds(-60_000, -60_000, -60_000, 100_000, 100_000, 100_000);
        if (kind == IndexKind.TETREE) { // as k-NN refuses one there
            assertThrows(IllegalArgumentException.class, () -> world.nearest(query, Double.POSITIVE_INFINITY));
            assertThrows(IllegalArgumentException.class, () -> world.visited(region));
        } else {
            world.agrees(query, Double.POSITIVE_INFINITY);
            assertEquals(world.meeting(region), world.visited(region));
        }
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void anEmptyIndexHasNoAnswer(IndexKind kind) {
        var world = new World(kind);
        var calls = new AtomicInteger();
        assertNull(world.nearest(new Point3f(1, 1, 1), Double.POSITIVE_INFINITY));
        assertTrue(world.index.visitEntitiesIn(new VolumeBounds(0, 0, 0, 1e6f, 1e6f, 1e6f), (id, content) -> {
            calls.incrementAndGet();
            return false;
        }));
        assertEquals(0, calls.get());
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void oneEntityIsTheNearestUpToAndIncludingTheMaximum(IndexKind kind) {
        for (var bounded : new boolean[] { false, true }) {
            var world = new World(kind);
            var at = new Point3f(100_000, 100_000, 100_000);
            var thing = bounded ? new Thing(at, new EntityBounds(at, 5_000f), null) : new Thing(at, null, null);
            var id = world.add(7, thing, LEVEL);
            var query = new Point3f(130_000, 100_000, 100_000);
            var distance = bounded ? 25_000 : 30_000;

            var expected = new AbstractSpatialIndex.NearestEntity<>(id, "e7", (double) distance);
            assertEquals(expected, world.nearest(query, Double.POSITIVE_INFINITY));
            assertEquals(expected, world.nearest(query, distance));
            assertNull(world.nearest(query, Math.nextDown((double) distance)));
        }
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void tiesGoToTheLeastId(IndexKind kind) {
        var world = new World(kind);
        var centre = new Point3f(300_000, 300_000, 300_000);
        // six as far from the centre as one another, and many in one place, added with the least id in the middle
        var around = new float[][] { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 },
                                     { 0, 0, -1 } };
        var numbers = new long[] { 45, 41, 12, 44, 43, 42 };
        for (var i = 0; i < around.length; i++) {
            var at = new Point3f(centre.x + 4_096 * around[i][0], centre.y + 4_096 * around[i][1],
                                 centre.z + 4_096 * around[i][2]);
            world.add(numbers[i], new Thing(at, null, null), LEVEL);
        }
        for (var number : new long[] { 90, 80, 30, 70, 31, 99, 60, 50, 98, 97 }) {
            world.add(number, new Thing(new Point3f(400_000, 400_000, 400_000), null, null), LEVEL);
        }

        assertEquals(new LongEntityID(12), world.nearest(centre, Double.POSITIVE_INFINITY).entityId());
        assertEquals(new LongEntityID(12), world.nearest(centre, 4_096).entityId());
        assertEquals(new LongEntityID(30),
                     world.nearest(new Point3f(400_000, 400_000, 400_000), Double.POSITIVE_INFINITY).entityId());
        // every distance infinite: still the least id of them all
        assertEquals(new LongEntityID(12),
                     world.index.nearestEntity(centre, Double.POSITIVE_INFINITY,
                                               (id, content) -> Double.POSITIVE_INFINITY).orElseThrow().entityId());
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aBoxReachingFarOutOfItsCellIsFound(IndexKind kind) {
        var world = new World(kind);
        var random = new Random(31);
        for (var i = 0; i < 100; i++) {
            world.add(i, new Thing(new Point3f(100_000 + random.nextInt(4_000), 100_000 + random.nextInt(4_000),
                                               100_000 + random.nextInt(4_000)), null, null), LEVEL);
        }
        // filed far away, its box ends a hundred from the query
        var long1 = new Thing(new Point3f(140_000, 90_000, 100_000),
                              new EntityBounds(new Point3f(90_100, 89_900, 99_900), new Point3f(140_100, 90_100, 100_100)),
                              null);
        var id = world.add(500, long1, LEVEL);
        var query = new Point3f(90_000, 90_000, 100_000);

        assertEquals(new AbstractSpatialIndex.NearestEntity<>(id, "e500", 100.0),
                     world.nearest(query, Double.POSITIVE_INFINITY));
        assertEquals(Set.of(id), world.visited(new VolumeBounds(89_000, 89_000, 99_000, 91_000, 91_000, 101_000)));
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void theAnswersFollowEveryWrite(IndexKind kind) {
        var world = new World(kind).filled(37, 200);
        var index = world.index;
        var manager = index.getEntityManager();
        var query = new Point3f(201_000, 201_000, 201_000);
        var region = new VolumeBounds(199_000, 199_000, 199_000, 204_000, 204_000, 204_000);
        Runnable agree = () -> {
            world.agrees(query, Double.POSITIVE_INFINITY);
            assertEquals(world.meeting(region), world.visited(region));
        };
        agree.run();

        var near = new Point3f(201_010, 201_000, 201_000);
        var id = world.add(1_000, new Thing(near, null, null), LEVEL);
        agree.run();

        var moved = new Point3f(350_000, 350_000, 350_000);
        index.updateEntity(id, moved, LEVEL);
        world.things.put(id, new Thing(moved, null, null));
        agree.run();

        // through the manager, past the index
        manager.updateEntityPosition(id, near);
        world.things.put(id, new Thing(near, null, null));
        agree.run();

        manager.getEntity(id).setPosition(moved);
        world.things.put(id, new Thing(moved, null, null));
        agree.run();

        var bounds = new EntityBounds(new Point3f(200_990, 200_990, 200_990), new Point3f(351_000, 351_000, 351_000));
        manager.setEntityBounds(id, bounds);
        world.things.put(id, new Thing(moved, bounds, null));
        agree.run();

        index.removeEntity(id);
        world.things.remove(id);
        agree.run();

        for (var gone : List.copyOf(world.things.keySet())) {
            index.removeEntity(gone);
            world.things.remove(gone);
        }
        agree.run();
        assertNull(world.nearest(query, Double.POSITIVE_INFINITY));
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void theVisitorStopsWhenToldToAndMayReadTheIndex(IndexKind kind) {
        var world = new World(kind).filled(41, 200);
        var all = new VolumeBounds(0, 0, 0, 1e7f, 1e7f, 1e7f);
        var calls = new AtomicInteger();

        assertFalse(world.index.visitEntitiesIn(all, (id, content) -> {
            world.agrees(world.things.get(id).position, Double.POSITIVE_INFINITY); // a query from inside a query
            return calls.incrementAndGet() < 5;
        }));
        assertEquals(5, calls.get());
    }

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void theDistanceIsAskedOnlyOfBoxesNearEnough(IndexKind kind) {
        var world = new World(kind).filled(43, 2_000);
        var random = new Random(44);
        var asked = new AtomicInteger();
        var queries = 100;
        for (var i = 0; i < queries; i++) {
            var query = anywhere(random);
            world.index.nearestEntity(query, Double.POSITIVE_INFINITY, (id, content) -> {
                asked.incrementAndGet();
                return world.things.get(id).distance(query);
            });
        }
        assertTrue(asked.get() < 100 * queries, "asked of " + asked.get() + " for " + queries + " queries of 2000");
    }

    @Test
    void badQueriesAreRefused() {
        var world = new World(IndexKind.OCTREE).filled(47, 20);
        var index = world.index;
        var point = new Point3f(1, 1, 1);
        assertThrows(IllegalArgumentException.class, () -> world.nearest(new Point3f(Float.NaN, 1, 1), 1));
        assertThrows(IllegalArgumentException.class,
                     () -> world.nearest(new Point3f(1, Float.POSITIVE_INFINITY, 1), 1));
        assertThrows(IllegalArgumentException.class, () -> world.nearest(point, -1));
        assertThrows(IllegalArgumentException.class, () -> world.nearest(point, Double.NaN));
        assertThrows(IllegalArgumentException.class,
                     () -> index.nearestEntity(point, Double.POSITIVE_INFINITY, (id, content) -> -1.0));
        assertThrows(IllegalArgumentException.class, () -> world.visited(new VolumeBounds(2, 0, 0, 1, 1, 1)));
        assertThrows(IllegalArgumentException.class,
                     () -> world.visited(new VolumeBounds(0, Float.NaN, 0, 1, 1, 1)));
    }

    @Test
    void aDistanceThatIsNoNumberIsPassedOver() {
        var world = new World(IndexKind.SFC).filled(53, 50);
        var query = new Point3f(200_000, 200_000, 200_000);
        var first = world.nearest(query, Double.POSITIVE_INFINITY).entityId();

        var next = world.index.nearestEntity(query, Double.POSITIVE_INFINITY,
                                             (id, content) -> id.equals(first) ? Double.NaN
                                                                               : world.things.get(id).distance(query));

        world.things.remove(first);
        assertEquals(world.expected(query, Double.POSITIVE_INFINITY), next.orElseThrow());
    }

    @Test
    void anEntityWhoseBoxIsNoNumberHidesNoOther() {
        var world = new World(IndexKind.OCTREE).filled(59, 50);
        var lost = new LongEntityID(1);
        var nothing = new Point3f(Float.NaN, Float.NaN, Float.NaN);
        world.index.getEntityManager().setEntityBounds(lost, new EntityBounds(nothing, nothing));
        world.things.remove(lost);
        var all = new VolumeBounds(0, 0, 0, 1e7f, 1e7f, 1e7f);

        assertEquals(world.meeting(all), world.visited(all));
        world.agrees(new Point3f(200_000, 200_000, 200_000), Double.POSITIVE_INFINITY);
    }

    @Test
    void queriesBesideAWriterFindTheEntityThatStays() throws InterruptedException {
        var world = new World(IndexKind.SFC);
        var at = new Point3f(100_000, 100_000, 100_000);
        var stays = world.add(1, new Thing(at, null, null), LEVEL);
        var done = new AtomicBoolean();
        var failed = new AtomicReference<Throwable>();
        var readers = new ArrayList<Thread>();
        for (var i = 0; i < 3; i++) {
            readers.add(Thread.ofPlatform().start(() -> {
                try {
                    do {
                        var found = world.index.nearestEntity(at, 1_000, (id, content) -> 0.0);
                        assertEquals(stays, found.orElseThrow().entityId());
                    } while (!done.get());
                } catch (Throwable t) {
                    failed.compareAndSet(null, t);
                }
            }));
        }
        try {
            for (var i = 2; i < 500; i++) {
                var id = new LongEntityID(i);
                world.index.insert(id, new Point3f(500_000 + i * 100, 500_000, 500_000), LEVEL, "churn");
                if (i % 3 == 0) {
                    world.index.removeEntity(id);
                }
            }
        } finally {
            done.set(true);
        }
        for (var reader : readers) {
            reader.join();
        }
        assertNull(failed.get());
    }
}
