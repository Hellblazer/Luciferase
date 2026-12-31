// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityManager;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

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

        // the batch inserts; nothing has been generated yet, so their ids run from 0
        var places = places(201_100, 8);
        var ids = index.insertBatch(places, names(0, 8), LEVEL);
        record(world, 0, ids, i -> new Thing(places.get(i), null, null));
        agree.run();

        var more = places(201_500, 8); // too few to be shared out between threads
        try {
            var result = index.insertBatchParallel(more, names(8, 8), LEVEL);
            record(world, 8, result.getInsertedIds(), i -> new Thing(more.get(i), null, null));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        agree.run();

        var boxes = places(202_500, 8).stream().map(at -> new EntityBounds(at, 700f)).toList();
        var spanning = index.insertBatchWithSpanning(boxes, names(16, 8), LEVEL);
        record(world, 16, spanning, i -> new Thing(boxes.get(i).getCenter(), boxes.get(i), null));
        agree.run();

        var centre = new Point3f(202_000, 202_000, 202_000);
        manager.setEntityCollisionShape(ids.getFirst(), new SphereShape(centre, 3_000));
        world.things.put(ids.getFirst(), new Thing(world.things.get(ids.getFirst()).position,
                                                   new EntityBounds(centre, 3_000f), null));
        agree.run();

        // a batch that fails part way, and takes out again what it had stored
        var armed = new AtomicBoolean(true);
        var changes = new AtomicInteger();
        manager.addChangeListener(changed -> {
            if (armed.get() && changes.incrementAndGet() >= 7) {
                throw new IllegalStateException("forced");
            }
        });
        assertThrows(IllegalStateException.class,
                     () -> index.insertBatch(places(201_700, 8), names(24, 8), LEVEL));
        armed.set(false);
        assertEquals(world.things.size(), index.entityCount(), "the batch stored nothing");
        agree.run();

        index.clear();
        world.things.clear();
        agree.run();
        assertNull(world.nearest(query, Double.POSITIVE_INFINITY));
    }

    private static List<Point3f> places(float from, int count) {
        return IntStream.range(0, count).mapToObj(i -> new Point3f(from + 40 * i, from, from)).toList();
    }

    private static List<String> names(long from, int count) {
        return IntStream.range(0, count).mapToObj(i -> "e" + (from + i)).toList();
    }

    /** Note that a batch stored {@code ids}, which are to run from {@code first}. */
    private static void record(World world, long first, List<LongEntityID> ids, IntFunction<Thing> thing) {
        for (var i = 0; i < ids.size(); i++) {
            assertEquals(first + i, ids.get(i).getValue());
            world.things.put(ids.get(i), thing.apply(i));
        }
    }

    /** The writes of an entity's bounds. */
    private enum BoundsWrite {
        BOUNDS, COLLISION_SHAPE, REWRITE
    }

    @ParameterizedTest
    @EnumSource(BoundsWrite.class)
    void aBoundsListenerThatThrowsLeavesNoAnswerStale(BoundsWrite write) {
        var world = new World(IndexKind.OCTREE).filled(61, 100);
        var manager = world.index.getEntityManager();
        var at = new Point3f(300_000, 300_000, 300_000);
        var id = world.add(1_000, new Thing(at, new EntityBounds(at, 10f), null), LEVEL);
        var grown = new EntityBounds(at, 5_000f);
        var query = new Point3f(304_000, 300_000, 300_000);
        assertAgreesWithTheRegionQuery(world, query);
        var count = manager.modificationCount();
        manager.addBoundsListener(changed -> {
            throw new IllegalStateException("forced");
        });

        assertThrows(IllegalStateException.class, () -> {
            switch (write) {
                case BOUNDS -> manager.setEntityBounds(id, grown);
                case COLLISION_SHAPE -> manager.setEntityCollisionShape(id, new SphereShape(at, 5_000));
                case REWRITE -> manager.createOrUpdateEntity(id, "e1000", at, grown);
            }
        });

        world.things.put(id, new Thing(at, grown, null));
        assertAgreesWithTheRegionQuery(world, query);
        assertEquals(new AbstractSpatialIndex.NearestEntity<>(id, "e1000", 0.0), world.nearest(query, 0));
        assertTrue(manager.modificationCount() > count, "the change is counted");
    }

    /** The writes that forget a location an entity has. */
    private enum Forgetting {
        REMOVE_ENTITY, CLEAR, REMOVE_LOCATION, CLEAR_LOCATIONS
    }

    @ParameterizedTest
    @EnumSource(Forgetting.class)
    void aForgottenLocationListenerThatThrowsLeavesNoAnswerStale(Forgetting write) {
        var world = new World(IndexKind.OCTREE).filled(67, 100);
        var manager = world.index.getEntityManager();
        var at = new Point3f(300_000, 300_000, 300_000);
        var id = world.add(1_000, new Thing(at, new EntityBounds(at, 10f), null), LEVEL);
        assertAgreesWithTheRegionQuery(world, at);
        var count = manager.modificationCount();
        manager.addForgottenLocationListener((forgotten, key) -> {
            throw new IllegalStateException("forced");
        });

        assertThrows(IllegalStateException.class, () -> {
            switch (write) {
                case REMOVE_ENTITY -> manager.removeEntity(id); // past the index: its nodes still list it
                case CLEAR -> world.index.clear();
                case REMOVE_LOCATION -> forgetALocation(manager, id);
                case CLEAR_LOCATIONS -> manager.clearEntityLocations(id);
            }
        });

        // a location forgotten moves no box: only the count tells of it
        if (write == Forgetting.REMOVE_ENTITY) {
            world.things.remove(id);
            assertAgreesWithTheRegionQuery(world, at);
        } else if (write == Forgetting.CLEAR) {
            world.things.clear();
            assertEquals(0, manager.getEntityCount(), "cleared whatever the listener throws");
            assertAgreesWithTheRegionQuery(world, at);
        }
        assertTrue(manager.modificationCount() > count, "the change is counted");
    }

    @Test
    void aRecordedLocationListenerThatThrowsLeavesTheChangeCounted() {
        var world = new World(IndexKind.OCTREE).filled(71, 10);
        var manager = world.index.getEntityManager();
        var id = new LongEntityID(1);
        var putBack = forgetALocation(manager, id);
        var count = manager.modificationCount();
        manager.addRecordedLocationListener((recorded, key) -> {
            throw new IllegalStateException("forced");
        });

        assertThrows(IllegalStateException.class, putBack::run);

        assertTrue(manager.modificationCount() > count, "the change is counted");
    }

    /** Take one of the entity's locations from it; what is answered records it again. */
    private static <Key extends SpatialKey<Key>> Runnable forgetALocation(
    EntityManager<Key, LongEntityID, String> manager, LongEntityID id) {
        var location = manager.getEntityLocations(id).iterator().next();
        manager.removeEntityLocation(id, location);
        return () -> manager.addEntityLocation(id, location);
    }

    /** A failed batch is taken out whole, though the listeners its removal calls throw too. */
    @Test
    void aForgottenLocationListenerThatThrowsDoesNotStopABatchBeingUndone() {
        var world = new World(IndexKind.OCTREE).filled(73, 100);
        var index = world.index;
        var manager = index.getEntityManager();
        index.clear();
        world.things.clear();
        var at = new Point3f(201_000, 201_000, 201_000);
        assertNull(world.nearest(at, Double.POSITIVE_INFINITY));
        var changes = new AtomicInteger();
        manager.addChangeListener(changed -> {
            if (changes.incrementAndGet() == 7) {
                throw new IllegalStateException("forced");
            }
        });
        manager.addForgottenLocationListener((forgotten, key) -> {
            throw new IllegalStateException("thrown while undoing");
        });

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> index.insertBatch(places(201_000, 8), names(0, 8), LEVEL));

        assertEquals("forced", thrown.getMessage());
        assertEquals(0, manager.getEntityCount(), "the batch stored nothing");
        assertAgreesWithTheRegionQuery(world, at);
    }

    /** The visitor and the nearest query against brute force and against {@code entitiesInRegion}, about {@code at}. */
    private static void assertAgreesWithTheRegionQuery(World world, Point3f at) {
        var region = new Spatial.Cube(at.x - 2_000, at.y - 2_000, at.z - 2_000, 4_000);
        var bounds = region(new Point3f(region.originX(), region.originY(), region.originZ()), 4_000, 4_000, 4_000);
        assertEquals(world.meeting(bounds), world.visited(bounds), "brute force in " + region);
        assertEquals(new HashSet<>(world.index.entitiesInRegion(region)), world.visited(bounds), "region " + region);
        world.agrees(at, Double.POSITIVE_INFINITY);
    }

    /**
     * The caller's distance may come out a place below the distance to the box, its rounding being its own. Such an
     * entity still ties with one found before it, and is still within a maximum of that distance.
     */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aDistanceAPlaceShortOfItsBoxIsNotPrunedAway(IndexKind kind) {
        var query = new Point3f(100_000, 100_000, 100_000);
        var short1 = Math.nextDown(100.0);
        // once on each side, so that in one of the two the entity at 99 is met before the one at 100
        for (var side : new int[] { 1, -1 }) {
            var world = new World(kind);
            world.add(9, new Thing(new Point3f(query.x - side * 99, query.y, query.z), null, null), LEVEL);
            var least = world.add(2, new Thing(new Point3f(query.x + side * 100, query.y, query.z), null, null), LEVEL);

            var found = world.index.nearestEntity(query, Double.POSITIVE_INFINITY, (id, content) -> short1);

            assertEquals(least, found.orElseThrow().entityId(), "the tie goes to the least id, side " + side);
        }
        var world = new World(kind);
        var alone = world.add(2, new Thing(new Point3f(query.x + 100, query.y, query.z), null, null), LEVEL);
        assertEquals(alone, world.index.nearestEntity(query, short1, (id, content) -> short1).orElseThrow().entityId());
    }

    /**
     * Triangles with fractional corners, small ones well away from the origin and larger ones far from it, where a
     * float's last place is no small part of a triangle. Not on a prism, whose x and y together stay under its size.
     */
    @ParameterizedTest
    @EnumSource(value = IndexKind.class, names = "PRISM", mode = EnumSource.Mode.EXCLUDE)
    void trianglesWithFractionalCornersAreFoundFarFromTheOrigin(IndexKind kind) {
        for (var place : new float[][] { { 1, 1_000 }, { 1_000, 1_000_000 } }) {
            var extent = place[0];
            var offset = place[1];
            var world = new World(kind);
            var random = new Random(79);
            for (var i = 0; i < 300; i++) {
                var at = within(random, offset, extent, 0, 1);
                var triangle = new Point3f[3];
                for (var corner = 0; corner < 3; corner++) {
                    triangle[corner] = within(random, -0.1f * extent, 0.2f * extent, 0, 1);
                    triangle[corner].add(at);
                }
                var bounds = World.bounds(triangle);
                world.add(i, new Thing(bounds.getCenter(), bounds, triangle), LEVEL);
            }
            var met = 0;
            var none = 0;
            for (var i = 0; i < 300; i++) {
                var query = within(random, offset, extent, -0.25f, 1.25f);
                var maxDistance = i % 4 == 0 ? extent * 0.05 : Double.POSITIVE_INFINITY;
                world.agrees(query, maxDistance);
                none += world.expected(query, maxDistance) == null ? 1 : 0;

                var side = extent * (i % 2 == 0 ? 0.3f : 0.05f);
                var region = region(query, side, side, side);
                var expected = world.meeting(region);
                met += expected.size();
                assertEquals(expected, world.visited(region), () -> "region " + region);
            }
            assertTrue(met > 300 && none > 0, "enough to tell at " + offset + ": met " + met + ", none " + none);
        }
    }

    /** A point whose coordinates are {@code extent} times between {@code from} and {@code to} past {@code offset}. */
    private static Point3f within(Random random, float offset, float extent, float from, float to) {
        return new Point3f(offset + extent * (from + (to - from) * random.nextFloat()),
                           offset + extent * (from + (to - from) * random.nextFloat()),
                           offset + extent * (from + (to - from) * random.nextFloat()));
    }

    /**
     * A query waits for a write under way: the writer is stopped in a change listener, the index half written and its
     * write lock held.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aQueryWaitsForTheWriteUnderWay(boolean visit) throws InterruptedException {
        var world = new World(IndexKind.SFC).filled(83, 20);
        var lock = (ReentrantReadWriteLock) world.index.lock;
        var at = new Point3f(100_000, 100_000, 100_000);
        var id = new LongEntityID(1_000);
        world.things.put(id, new Thing(at, null, null));
        var region = region(at, 10, 10, 10);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stop = new AtomicBoolean(true);
        world.index.getEntityManager().addChangeListener(changed -> {
            if (stop.compareAndSet(true, false)) {
                writing.countDown();
                await(release);
            }
        });
        var found = new AtomicReference<Object>();
        var writer = Thread.ofPlatform().start(() -> world.index.insert(id, at, LEVEL, "e1000"));
        var reader = new Thread(() -> found.set(visit ? world.visited(region)
                                                      : world.nearest(at, Double.POSITIVE_INFINITY)));
        try {
            await(writing);
            reader.start();
            await(() -> lock.hasQueuedThread(reader) || !reader.isAlive());
            assertTrue(lock.hasQueuedThread(reader), "the query waits for the writer");
            assertNull(found.get());
        } finally {
            release.countDown();
        }
        writer.join();
        reader.join();
        assertEquals(visit ? world.meeting(region) : world.expected(at, Double.POSITIVE_INFINITY), found.get());
    }

    /** Stops the one thread it is set for at the next hash of an id, which a build of the tree makes of every id. */
    private static final class Stop {
        private final    CountDownLatch reached = new CountDownLatch(1);
        private final    CountDownLatch release = new CountDownLatch(1);
        private volatile Thread         thread;

        private void pass() {
            if (Thread.currentThread() == thread) {
                thread = null;
                reached.countDown();
                await(release);
            }
        }
    }

    private record StoppingID(long number, Stop stop) implements EntityID {
        @Override
        public int hashCode() {
            stop.pass();
            return Long.hashCode(number);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof StoppingID id && id.number == number;
        }

        @Override
        public int compareTo(EntityID other) {
            return Long.compare(number, ((StoppingID) other).number);
        }

        @Override
        public String toDebugString() {
            return "StoppingID[" + number + "]";
        }
    }

    @Test
    void queriesThatFindTheTreeOutOfDateWaitForTheOneThatBuildsIt() throws InterruptedException {
        var stop = new Stop();
        var numbers = new AtomicInteger();
        var index = new SFCArrayIndex<StoppingID, String>(() -> new StoppingID(numbers.getAndIncrement(), stop));
        for (var i = 0; i < 20; i++) {
            index.insert(new StoppingID(i, stop), new Point3f(1_000 + 10 * i, 1_000, 1_000), LEVEL, "e" + i);
        }
        var at = new Point3f(1_000, 1_000, 1_000);
        var answers = new AtomicInteger();
        Runnable query = () -> {
            var found = index.nearestEntity(at, Double.POSITIVE_INFINITY, (id, content) -> 10.0 * id.number());
            if (found.orElseThrow().entityId().number() == 0) {
                answers.incrementAndGet();
            }
        };
        var builder = new Thread(query);
        var other = new Thread(query);
        stop.thread = builder;
        try {
            builder.start();
            await(stop.reached);
            other.start();
            await(() -> waitsToBuild(other) || !other.isAlive());
            assertTrue(waitsToBuild(other), "the second query waits for the first's tree");
        } finally {
            stop.release.countDown();
        }
        builder.join();
        other.join();
        assertEquals(2, answers.get());
    }

    private static boolean waitsToBuild(Thread thread) {
        var stack = thread.getStackTrace();
        return thread.getState() == Thread.State.BLOCKED && stack.length > 0 && stack[0].getMethodName()
                                                                                       .equals("currentBoxTree");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "waited too long");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void await(BooleanSupplier condition) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "waited too long");
            Thread.onSpinWait();
        }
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

    /**
     * Queries that build trees while entities come and go neither throw nor lose one that no write touches. That they
     * lock is checked by {@link #aQueryWaitsForTheWriteUnderWay} and the test after it, not here.
     */
    @Test
    void queriesBesideAWriterDoNotThrowAndKeepAnUntouchedEntity() throws InterruptedException {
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
