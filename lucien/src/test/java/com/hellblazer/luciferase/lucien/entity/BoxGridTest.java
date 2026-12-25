/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link BoxGrid} against a walk of every box.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class BoxGridTest {

    private static final float[] ODD = { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1e30f, -1e30f,
                                         Float.MAX_VALUE, -0.0f, Float.MIN_VALUE, -Float.MIN_VALUE, 0x1p30f,
                                         0x1p31f };

    private static float coordinate(Random random) {
        return switch (random.nextInt(12)) {
            case 0 -> ODD[random.nextInt(ODD.length)];
            case 1 -> (random.nextInt(9) - 4) * (1 << random.nextInt(22)); // on a cell boundary
            case 2 -> -random.nextFloat() * 3_000_000;
            case 3, 4, 5 -> random.nextInt(64) - 16; // crowded, so that boxes overlap
            default -> random.nextFloat() * 2_200_000;
        };
    }

    /** A side: nothing, a power of two, just off one, any length, or inverted. */
    private static float side(Random random) {
        var power = (float) (1 << random.nextInt(23));
        return switch (random.nextInt(7)) {
            case 0 -> 0;
            case 1 -> power;
            case 2 -> Math.nextUp(power);
            case 3 -> Math.nextDown(power);
            case 4 -> random.nextInt(20);
            case 5 -> random.nextInt(8) == 0 ? -power : random.nextFloat() * power;
            default -> random.nextFloat() * 100;
        };
    }

    private static EntityBounds box(Random random) {
        var min = new Point3f(coordinate(random), coordinate(random), coordinate(random));
        var max = random.nextInt(16) == 0 ? new Point3f(coordinate(random), coordinate(random), coordinate(random))
                                          : new Point3f(min.x + side(random), min.y + side(random),
                                                        min.z + side(random));
        return new EntityBounds(min, max);
    }

    /** A point of the box or beside it: on a face, between two faces, or just past one. */
    private static float along(Random random, float min, float max) {
        return switch (random.nextInt(6)) {
            case 0 -> min;
            case 1 -> max;
            case 2 -> Math.nextDown(min);
            case 3 -> Math.nextUp(max);
            default -> min + random.nextFloat() * (max - min);
        };
    }

    private static Set<Integer> walk(Map<Integer, EntityBounds> model, Point3f p) {
        return model.entrySet()
                    .stream()
                    .filter(e -> e.getValue() != null && e.getValue().intersectsCube(p.x, p.y, p.z, 0))
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
    }

    @Test
    void holdsWhatAWalkOfEveryBoxFinds() {
        var random = new Random(73);
        var grid = new BoxGrid<Integer>();
        var model = new HashMap<Integer, EntityBounds>();
        var levels = new HashMap<Integer, Byte>();
        int hits = 0;
        for (int step = 0; step < 20_000; step++) {
            var id = random.nextInt(150);
            switch (random.nextInt(10)) {
                case 0, 1, 2, 3 -> {
                    var bounds = random.nextInt(20) == 0 ? null : box(random);
                    var level = (byte) random.nextInt(22);
                    grid.put(id, level, bounds);
                    model.put(id, bounds);
                    levels.put(id, level);
                }
                case 4, 5 -> {
                    var bounds = box(random);
                    grid.rebound(id, bounds);
                    if (model.containsKey(id)) {
                        model.put(id, bounds);
                    }
                }
                case 6, 7 -> {
                    grid.remove(id);
                    model.remove(id);
                    levels.remove(id);
                }
                default -> {
                }
            }
            if (step % 6_000 == 5_999) {
                grid.clear();
                model.clear();
                levels.clear();
            }
            assertEquals(model.isEmpty(), grid.isEmpty(), "step " + step);
            var points = new ArrayList<Point3f>();
            points.add(new Point3f(coordinate(random), coordinate(random), coordinate(random)));
            var some = model.values().stream().filter(b -> b != null).toList();
            for (int i = 0; i < 3 && !some.isEmpty(); i++) {
                var b = some.get(random.nextInt(some.size()));
                points.add(new Point3f(along(random, b.getMinX(), b.getMaxX()), along(random, b.getMinY(), b.getMaxY()),
                                       along(random, b.getMinZ(), b.getMaxZ())));
            }
            for (var p : points) {
                var found = grid.holding(p);
                var ids = found.stream().map(BoxGrid.Box::id).collect(Collectors.toSet());
                assertEquals(walk(model, p), ids, "step " + step + " at " + p);
                assertEquals(ids.size(), found.size(), "a box once");
                found.forEach(box -> assertEquals(levels.get(box.id()), box.level(), "level of " + box.id()));
                hits += found.size();
            }
        }
        assertTrue(hits > 20_000, "points in boxes: " + hits);
    }

    /** A cell holds one box as it is, a few in an array and more in a map: all three, filled and emptied. */
    @Test
    void manyBoxesInOnePlaceAreKeptAndDroppedOneByOne() {
        var random = new Random(8);
        var grid = new BoxGrid<Integer>();
        var model = new HashMap<Integer, EntityBounds>();
        var at = new Point3f(5_000, 6_000, 7_000);
        for (int round = 0; round < 3; round++) {
            for (int step = 0; step < 600; step++) {
                var id = random.nextInt(40);
                // Mostly writes while the cell fills, mostly removals while it empties
                if (random.nextInt(4) < (step < 300 ? 3 : 1)) {
                    var bounds = new EntityBounds(at, 90 + random.nextInt(8));
                    if (random.nextBoolean()) {
                        grid.put(id, (byte) 9, bounds);
                        model.put(id, bounds);
                    } else {
                        grid.rebound(id, bounds);
                        model.computeIfPresent(id, (key, old) -> bounds);
                    }
                } else {
                    grid.remove(id);
                    model.remove(id);
                }
                var p = new Point3f(at.x + random.nextInt(200) - 100, at.y, at.z);
                var found = grid.holding(p);
                assertEquals(walk(model, p), found.stream().map(BoxGrid.Box::id).collect(Collectors.toSet()),
                             "round " + round + " step " + step);
                assertEquals(walk(model, p).size(), found.size(), "a box once");
            }
            for (var id : new ArrayList<>(model.keySet())) {
                grid.remove(id);
                model.remove(id);
                assertEquals(model.keySet(),
                             grid.holding(at).stream().map(BoxGrid.Box::id).collect(Collectors.toSet()));
            }
            assertTrue(grid.isEmpty());
        }
    }

    @Test
    void aQueryBesideAWriteNeverLosesABoxThatHoldsThePointThroughout() throws InterruptedException {
        var grid = new BoxGrid<Integer>();
        var point = new Point3f(1_000, 2_000, 3_000);
        var sizes = List.of(1f, 100f, 70_000f, 3f, 5_000_000_000f);
        grid.put(1, (byte) 4, new EntityBounds(point, 2));
        var started = new CountDownLatch(3);
        var done = new AtomicBoolean();
        var missed = new AtomicInteger();
        var reads = new AtomicLongArray(3);
        var thrown = new ConcurrentLinkedQueue<Throwable>();
        var readers = new HashSet<Thread>();
        for (int r = 0; r < 3; r++) {
            var reader = r;
            readers.add(Thread.ofPlatform().uncaughtExceptionHandler((thread, e) -> {
                thrown.add(e);
                started.countDown();
            }).start(() -> {
                while (!done.get()) {
                    if (grid.holding(point).isEmpty()) {
                        missed.incrementAndGet();
                    }
                    if (reads.getAndIncrement(reader) == 0) {
                        started.countDown();
                    }
                }
            }));
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "every reader reading before the first write");
        for (int i = 0; i < 20_000; i++) {
            grid.rebound(1, new EntityBounds(point, sizes.get(i % sizes.size())));
        }
        done.set(true);
        for (var reader : readers) {
            reader.join(10_000);
            assertFalse(reader.isAlive());
        }
        assertEquals(List.of(), List.copyOf(thrown), "thrown by a reader");
        for (int r = 0; r < 3; r++) {
            assertTrue(reads.get(r) > 0, "reader " + r + " read");
        }
        assertEquals(0, missed.get());
    }
}
