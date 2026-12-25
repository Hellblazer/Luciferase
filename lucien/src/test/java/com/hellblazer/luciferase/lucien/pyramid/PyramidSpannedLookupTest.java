/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityManager;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A lookup at a point of a spanned box returns it. Point location stops at a pyramid above the level asked for where it
 * finds no child to take a point, and a box is filed only in leaves, so there the box is found by its bounds
 * (Luciferase-8znoq.73).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PyramidSpannedLookupTest {

    private static final Point3f      SHORT  = new Point3f(792_827.94f, 792_876.3f, 793_605.0f);
    private static final EntityBounds AROUND = new EntityBounds(new Point3f(792_576, 792_832, 793_455),
                                                                new Point3f(793_344, 793_344, 793_605));
    private static final byte         LEVEL  = 13;

    private static PyramidIndex<LongEntityID, String> index(EntitySpanningPolicy policy) {
        return new PyramidIndex<>(new SequentialLongIDGenerator(), 4, (byte) 21, policy);
    }

    @Test
    void aPointThatLocationStopsShortOfIsStillInTheBoxThere() {
        var index = index(EntitySpanningPolicy.withSpanning());
        var id = new LongEntityID(1);
        var elsewhere = new LongEntityID(2);
        index.insert(id, AROUND.getCenter(), LEVEL, "a", AROUND);
        index.insert(elsewhere, AROUND.getCenter(), LEVEL, "b",
                     new EntityBounds(AROUND.getMin(), new Point3f(793_344, 793_344, 793_600)));
        var key = index.calculateSpatialIndex(SHORT, LEVEL);
        assertTrue(key.getLevel() < LEVEL && key.getTypeAtLevel(key.getLevel()) >= Pyramid.TYPE_6,
                   "fixture: location stops at a pyramid, " + key);

        var found = index.lookup(SHORT, LEVEL);
        assertTrue(found.contains(id), "a box that holds the point");
        assertFalse(found.contains(elsewhere), "a box that does not");
        assertQueriesFind(index, SHORT, id);
        var camera = new Point3f(SHORT.x, SHORT.y, SHORT.z + 500);
        var frustum = Frustum3D.createOrthographic(camera, SHORT, new Vector3f(0, 1, 0), SHORT.x - 5, SHORT.x + 5,
                                                   SHORT.y - 5, SHORT.y + 5, 1, 1_000);
        assertTrue(index.frustumCullIntersecting(frustum, camera)
                        .stream()
                        .anyMatch(seen -> id.equals(seen.entityId())), "frustumCullIntersecting");

        var near = new LongEntityID(3);
        index.insert(near, SHORT, LEVEL, "c", new EntityBounds(SHORT, 0.5f));
        assertTrue(index.findCollisions(id).stream().anyMatch(pair -> pair.involves(near)), "findCollisions");
        var cube = new Spatial.Cube(SHORT.x, SHORT.y, SHORT.z, 1);
        assertTrue(index.findCollisionsInRegion(cube).stream().anyMatch(pair -> pair.involves(id)),
                   "findCollisionsInRegion");
    }

    /**
     * Where location stops short the lookup tests the spanned boxes near the point, and no other: the boxes here count
     * how often they are asked whether they hold something.
     */
    @Test
    void aLookupThatStopsShortTestsOnlyTheSpannedBoxesNearItsPoint() {
        var index = index(EntitySpanningPolicy.withSpanning());
        var tested = new AtomicInteger();
        for (int i = 0; i < 200; i++) {
            var at = new Point3f(100_000 + 3_000 * i, 200_000, 1_900_000);
            index.insert(new LongEntityID(10 + i), at, LEVEL, "far", countedBounds(at, 300, tested));
        }
        var key = index.calculateSpatialIndex(SHORT, LEVEL);
        assertTrue(index.stoppedShort(key, SHORT, LEVEL), "fixture: location stops short, " + key);

        tested.set(0);
        assertTrue(index.lookup(SHORT, LEVEL).isEmpty());
        assertEquals(0, tested.get(), "boxes tested far from every box");

        var id = new LongEntityID(1);
        index.insert(id, AROUND.getCenter(), LEVEL, "a", AROUND);
        tested.set(0);
        assertEquals(List.of(id), index.lookup(SHORT, LEVEL));
        assertEquals(0, tested.get(), "no far box is tested beside a near one");
    }

    private static EntityBounds countedBounds(Point3f center, float radius, AtomicInteger tested) {
        return new EntityBounds(center, radius) {
            @Override
            public boolean intersectsCube(float x, float y, float z, float size) {
                tested.incrementAndGet();
                return super.intersectsCube(x, y, z, size);
            }
        };
    }

    /**
     * Between the roots location stops short at most points, and the boxes that reach there are recorded to be looked at
     * by their bounds, so a lookup there does not look through every entity.
     */
    @Test
    void aLookupBetweenTheRootsDoesNotLookThroughEveryEntity() {
        var index = index(EntitySpanningPolicy.withSpanning());
        var between = new Point3f(776, 993_644.75f, 5_825);
        var key = index.calculateSpatialIndex(between, (byte) 10);
        assertTrue(key.getLevel() < 10 && key.getTypeAtLevel(key.getLevel()) >= Pyramid.TYPE_6,
                   "fixture: location stops at a pyramid, " + key);

        assertFalse(index.stoppedShort(key, between, (byte) 10));
        assertTrue(index.stoppedShort(index.calculateSpatialIndex(SHORT, LEVEL), SHORT, LEVEL), "inside a root");
    }

    /** As at any other point, a box answers at the level it is filed at and not at a finer one. */
    @Test
    void aBoxSpannedAboveWhereLocationStopsAnswersAtItsOwnLevel() {
        var index = index(EntitySpanningPolicy.withSpanning());
        var id = new LongEntityID(1);
        var coarse = (byte) 3;
        index.insert(id, AROUND.getCenter(), coarse, "a", AROUND);
        assertTrue(index.calculateSpatialIndex(SHORT, LEVEL).getLevel() > coarse, "fixture: stops below the box");

        assertFalse(index.lookup(SHORT, LEVEL).contains(id));
        assertTrue(index.lookup(SHORT, coarse).contains(id));
    }

    /**
     * Where location stops short the lookup reads the spanned boxes and no other entity: the record of entities, which
     * counts what a walk of it hands out, is not walked.
     */
    @Test
    void aLookupThatStopsShortReadsSpannedBoxesAlone() throws ReflectiveOperationException {
        var index = index(EntitySpanningPolicy.withSpanning());
        var records = walkCounted(index.getEntityManager());
        for (int i = 0; i < 200; i++) {
            index.insert(new LongEntityID(10 + i), new Point3f(1_500_000 + 50 * i, 1_600_000, 1_900_000), LEVEL, "p");
        }
        index.getEntityManager().findEntitiesInRegion(0, 1, 0, 1, 0, 1);
        assertEquals(200, records.walked.getAndSet(0), "fixture: a walk of the entities is counted");
        var key = index.calculateSpatialIndex(SHORT, LEVEL);
        assertTrue(index.stoppedShort(key, SHORT, LEVEL), "fixture: location stops short, " + key);

        assertTrue(index.lookup(SHORT, LEVEL).isEmpty());
        assertEquals(0, records.walked.get(), "with no spanned box");

        var id = new LongEntityID(1);
        index.insert(id, AROUND.getCenter(), LEVEL, "a", AROUND);
        records.walked.set(0);
        assertEquals(List.of(id), index.lookup(SHORT, LEVEL));
        assertEquals(0, records.walked.get(), "with one");
    }

    /** Put a map that counts what walks of it hand out in the place of the manager's record of entities. */
    @SuppressWarnings("unchecked")
    private static <K, V> WalkCounted<K, V> walkCounted(Object manager) throws ReflectiveOperationException {
        var field = EntityManager.class.getDeclaredField("entities");
        field.setAccessible(true);
        var counted = new WalkCounted<>((Map<K, V>) field.get(manager));
        field.set(manager, counted);
        return counted;
    }

    /** Every walk of an {@link AbstractMap}, of its keys and values too, goes through its entry set. */
    private static final class WalkCounted<K, V> extends AbstractMap<K, V> {
        final         AtomicInteger walked = new AtomicInteger();
        private final Map<K, V>     records;

        WalkCounted(Map<K, V> records) {
            this.records = records;
        }

        @Override
        public Set<Map.Entry<K, V>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Map.Entry<K, V>> iterator() {
                    var entries = records.entrySet().iterator();
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            return entries.hasNext();
                        }

                        @Override
                        public Map.Entry<K, V> next() {
                            walked.incrementAndGet();
                            return entries.next();
                        }
                    };
                }

                @Override
                public int size() {
                    return records.size();
                }
            };
        }

        @Override
        public V get(Object key) {
            return records.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return records.containsKey(key);
        }

        @Override
        public V put(K key, V value) {
            return records.put(key, value);
        }

        @Override
        public V remove(Object key) {
            return records.remove(key);
        }

        @Override
        public int size() {
            return records.size();
        }

        @Override
        public void clear() {
            records.clear();
        }
    }

    /** The default policy does not span, so its box is looked at through its one node only. */
    @Test
    void aBoxThatWasNeverSpannedIsNotFoundThereByItsBounds() {
        var index = index(new EntitySpanningPolicy());
        var id = new LongEntityID(1);
        index.insert(id, AROUND.getCenter(), LEVEL, "a", AROUND);

        assertFalse(index.lookup(SHORT, LEVEL).contains(id));
    }

    /**
     * Seeded: boxes of a few cells, a third of them above the part of the cube between the roots, a third below it and a
     * third anywhere, each looked up at points inside it and on its faces.
     */
    @Test
    void everyPointOfASpannedBoxFindsIt() {
        var random = new Random(20_261_224L);
        var index = index(EntitySpanningPolicy.withSpanning());
        int points = 0, shortInside = 0;
        var missed = new ArrayList<String>();
        for (int b = 0; b < 300; b++) {
            var level = (byte) (10 + random.nextInt(6));
            float cell = 1 << (21 - level);
            var size = new float[] { cell * (0.5f + 3 * random.nextFloat()), cell * (0.5f + 3 * random.nextFloat()),
                                     cell * (0.5f + random.nextFloat()) };
            float x = 100_000 + random.nextInt(1_500_000), y = 100_000 + random.nextInt(1_500_000);
            float z = switch (b % 3) {
                case 0 -> Math.max(x + size[0], y + size[1]) + random.nextInt(100_000);
                case 1 -> Math.min(x, y) - size[2] - random.nextInt(50_000);
                default -> Math.min(x, y) + random.nextFloat() * Math.abs(x - y);
            };
            var box = new EntityBounds(new Point3f(x, y, z), new Point3f(x + size[0], y + size[1], z + size[2]));
            var id = new LongEntityID(b);
            index.insert(id, box.getCenter(), level, "a", box);
            for (int p = 0; p < 280; p++) {
                var point = new Point3f(within(random, x, size[0]), within(random, y, size[1]),
                                        within(random, z, size[2]));
                var key = index.calculateSpatialIndex(point, level);
                if (key.getLevel() < level && key.getTypeAtLevel(key.getLevel()) >= Pyramid.TYPE_6) {
                    if (point.z <= Math.min(point.x, point.y) || point.z >= Math.max(point.x, point.y)) {
                        shortInside++;
                    }
                    // the queries that go by cells do not locate the point; they find the box there as before
                    assertQueriesFind(index, point, id);
                }
                points++;
                if (!index.lookup(point, level).contains(id)) {
                    missed.add("box " + b + " level " + level + " at " + point);
                }
            }
        }
        assertEquals(84_000, points);
        assertTrue(shortInside > 0, "fixture: location stops short at some points inside a root");
        assertEquals(0, missed.size(),
                     () -> missed.size() + " missed, the first: " + missed.subList(0, Math.min(3, missed.size())));
    }

    private static void assertQueriesFind(PyramidIndex<LongEntityID, String> index, Point3f point, LongEntityID id) {
        var cube = new Spatial.Cube(point.x, point.y, point.z, 1);
        assertTrue(index.entitiesInRegion(cube).contains(id), () -> "entitiesInRegion at " + point);
        assertTrue(index.planeIntersectAll(Plane3D.parallelToYZ(point.x))
                        .stream()
                        .anyMatch(met -> id.equals(met.entityId())), () -> "planeIntersectAll at " + point);
        var from = new Point3f(point.x, point.y, point.z - 100);
        assertTrue(index.rayIntersectAll(new Ray3D(from, new Vector3f(0, 0, 1)))
                        .stream()
                        .anyMatch(hit -> id.equals(hit.entityId())), () -> "rayIntersectAll at " + point);
    }

    /** A coordinate of the box's extent from {@code min}: an end of it one time in four. */
    private static float within(Random random, float min, float size) {
        return switch (random.nextInt(8)) {
            case 0 -> min;
            case 1 -> min + size;
            default -> Math.min(min + size, min + random.nextFloat() * size);
        };
    }
}
