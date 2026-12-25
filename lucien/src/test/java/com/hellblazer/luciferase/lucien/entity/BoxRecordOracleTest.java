/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The boxes an index has recorded, against a walk of all of them, over random inserts, updates, moves, direct writes and
 * removals. A large box here is over the cap of cells at level 20 and at level 21, so it is recorded; a small one is
 * spanned over its cells and, on a PyramidIndex, is wholly inside a root, so it is not. Every box an index files or moves
 * here is centred in the domain, so that none of the large ones drops under the cap by leaving it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class BoxRecordOracleTest {

    private static final byte  LEVEL = 21;
    private static final float TOP   = 2_097_151;

    enum Kind {
        OCTREE, TETREE, SFC, PYRAMID;

        @SuppressWarnings("unchecked")
        <K extends SpatialKey<K>> AbstractSpatialIndex<K, LongEntityID, String> index() {
            var ids = new SequentialLongIDGenerator();
            var policy = EntitySpanningPolicy.withSpanning();
            return (AbstractSpatialIndex<K, LongEntityID, String>) (AbstractSpatialIndex<?, LongEntityID, String>) switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case SFC -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 21, policy);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 4, (byte) 21, policy);
            };
        }
    }

    /** A live entity: whether its box is a large one, where, and the level it was last filed at. */
    private record Live(boolean large, Point3f at, byte level) {
    }

    /** The level an index files at here: a large box goes to either of two, so that the records differ. */
    private byte filing(boolean large) {
        return large && random.nextBoolean() ? (byte) (LEVEL - 1) : LEVEL;
    }

    private final Random random = new Random(8073);

    private float within(float low, float high) {
        return low + random.nextFloat() * (high - low);
    }

    /** Anywhere for a large box, its edges included; z above x and y, inside a root, for a small one. */
    private Point3f position(boolean large) {
        if (!large) {
            var p = new Point3f(within(1_000, 900_000), within(1_000, 900_000), 0);
            p.z = within(Math.max(p.x, p.y) + 100, 2_000_000);
            return p;
        }
        return switch (random.nextInt(4)) {
            case 0 -> new Point3f(within(0, TOP), within(0, TOP), within(0, TOP));
            case 1 -> new Point3f(random.nextBoolean() ? 0 : TOP, within(0, TOP), within(0, TOP));
            // close together, so that boxes overlap
            default -> new Point3f(within(500_000, 510_000), within(500_000, 510_000), within(500_000, 510_000));
        };
    }

    private EntityBounds bounds(boolean large, Point3f at) {
        if (!large) {
            return new EntityBounds(at, new float[] { 0, 0.5f, 2 }[random.nextInt(3)]);
        }
        if (random.nextInt(6) == 0) {
            // Flat: one cell thick, and over the cap for its other two sides
            var z = (float) Math.floor(at.z) + 0.5f;
            return new EntityBounds(new Point3f(at.x - 2_200, at.y - 2_200, z),
                                    new Point3f(at.x + 2_200, at.y + 2_200, z));
        }
        var half = random.nextInt(8) == 0 ? within(10_000, 400_000) : within(300, 3_000);
        return new EntityBounds(at, half);
    }

    private static Point3f inDomain(Point3f p) {
        return new Point3f(Math.max(0, Math.min(TOP, p.x)), Math.max(0, Math.min(TOP, p.y)),
                           Math.max(0, Math.min(TOP, p.z)));
    }

    private float along(float min, float max) {
        var at = switch (random.nextInt(5)) {
            case 0 -> min;
            case 1 -> max;
            case 2 -> Math.nextDown(min);
            case 3 -> Math.nextUp(max);
            default -> within(min, max);
        };
        return Math.max(0, Math.min(TOP, at));
    }

    @ParameterizedTest
    @EnumSource
    void theRecordedBoxesAreThoseAWalkOfAllOfThemFinds(Kind kind) {
        run(kind);
    }

    private <K extends SpatialKey<K>> void run(Kind kind) {
        AbstractSpatialIndex<K, LongEntityID, String> index = kind.index();
        var manager = index.getEntityManager();
        var model = new LinkedHashMap<LongEntityID, Live>();
        long next = 1_000_000;
        int recordedHits = 0;
        for (int step = 0; step < 600; step++) {
            var ids = new ArrayList<>(model.keySet());
            var id = ids.isEmpty() ? null : ids.get(random.nextInt(ids.size()));
            var op = id == null || model.size() < 20 ? random.nextInt(2) : random.nextInt(13);
            switch (op) {
                case 0, 1 -> {
                    var large = random.nextInt(3) > 0;
                    var at = position(large);
                    var added = new LongEntityID(next++);
                    var level = filing(large);
                    index.insert(added, at, level, "a", bounds(large, at));
                    model.put(added, new Live(large, at, level));
                }
                case 2 -> {
                    var large = model.get(id).large();
                    var at = position(large);
                    var level = filing(large);
                    index.insert(id, at, level, "again", bounds(large, at));
                    model.put(id, new Live(large, at, level));
                }
                case 3, 4 -> {
                    var large = model.get(id).large();
                    var at = position(large);
                    // The update moves the box as far as it moves the position: from the box's centre it ends centred
                    // at the new one, whatever was written directly since
                    var shape = manager.getEntityCollisionShape(id);
                    manager.updateEntityPosition(id, inDomain(shape != null ? shape.getPosition()
                                                                            : manager.getEntityBounds(id).getCenter()));
                    var level = filing(large);
                    index.updateEntity(id, at, level);
                    model.put(id, new Live(large, at, level));
                }
                // The direct writes: a large box goes anywhere, a small one stays about its position
                case 5 -> {
                    if (model.get(id).large()) {
                        manager.updateEntityPosition(id, position(true));
                    }
                }
                case 6 -> {
                    var large = model.get(id).large();
                    var at = large ? position(true) : manager.getEntityPosition(id);
                    manager.createOrUpdateEntity(id, "direct", at, bounds(large, at));
                }
                case 7 -> {
                    var large = model.get(id).large();
                    var at = large ? position(true) : manager.getEntityPosition(id);
                    manager.setEntityBounds(id, bounds(large, at));
                }
                case 8 -> {
                    if (model.get(id).large()) {
                        index.setCollisionShape(id, new SphereShape(position(true), within(300, 3_000)));
                    }
                }
                case 9, 10 -> {
                    assertTrue(index.removeEntity(id));
                    model.remove(id);
                }
                case 11 -> {
                    var boxes = new ArrayList<EntityBounds>();
                    for (int i = 0; i < 3; i++) {
                        var at = position(true);
                        boxes.add(new EntityBounds(at, within(300, 3_000)));
                    }
                    var level = filing(true);
                    var added = index.insertBatchWithSpanning(boxes, List.of("x", "y", "z"), level);
                    for (int i = 0; i < 3; i++) {
                        model.put(added.get(i), new Live(true, boxes.get(i).getCenter(), level));
                    }
                }
                default -> {
                    if (random.nextInt(8) == 0) {
                        index.clear();
                        model.clear();
                    }
                }
            }

            var large = model.entrySet()
                             .stream()
                             .filter(e -> e.getValue().large())
                             .map(Map.Entry::getKey)
                             .collect(Collectors.toSet());
            assertEquals(large, new HashSet<>(manager.recordedFoundByBounds()), "the record at step " + step);
            var live = new ArrayList<>(model.keySet());
            for (int q = 0; q < 8 && !live.isEmpty(); q++) {
                var box = manager.getEntityBounds(live.get(random.nextInt(live.size())));
                var p = q == 0 ? new Point3f(within(0, TOP), within(0, TOP), within(0, TOP))
                               : new Point3f(along(box.getMinX(), box.getMaxX()), along(box.getMinY(), box.getMaxY()),
                                             along(box.getMinZ(), box.getMaxZ()));
                var holding = walk(manager, large, p);
                var found = manager.foundByBoundsHolding(p);
                assertEquals(holding, ids(found), "recorded, step " + step + " at " + p);
                for (var entry : found) {
                    assertEquals(model.get(entry.id()).level(), entry.level(),
                                 "level of " + entry.id() + ", step " + step);
                }
                recordedHits += holding.size();
                for (byte level = LEVEL - 1; level <= LEVEL; level++) {
                    var at = level;
                    var filed = holding.stream().filter(e -> model.get(e).level() == at).toList();
                    if (!filed.isEmpty()) {
                        assertTrue(index.lookup(p, level).containsAll(filed),
                                   "lookup at " + level + ", step " + step + " at " + p);
                    }
                }
            }
        }
        assertTrue(recordedHits > 500, "points in recorded boxes: " + recordedHits);
    }

    /**
     * A direct write that creates an entity can find that an insert of the same id got there first and recorded its
     * box: the record then goes by the box of the entity that replaced that one.
     */
    @Test
    void aBoxRecordedBeforeADirectWriteReplacesItsEntityGoesByTheNewBounds() {
        var early = new EntityBounds(new Point3f(100, 100, 100), 10);
        var late = new EntityBounds(new Point3f(9_000, 9_000, 9_000), 10);
        var between = new AtomicReference<Runnable>();
        var storage = new ConcurrentHashMap<LongEntityID, Entity<MortonKey, String>>() {
            @Override
            public Entity<MortonKey, String> put(LongEntityID id, Entity<MortonKey, String> entity) {
                var insert = between.getAndSet(null);
                if (insert != null) {
                    insert.run();
                }
                return super.put(id, entity);
            }
        };
        var manager = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator(), storage);
        var id = new LongEntityID(1);
        // Runs after the direct write has seen no entity and before it stores its own
        between.set(() -> {
            manager.createOrUpdateEntity(id, "first", early.getCenter(), early);
            manager.markFoundByBounds(id, (byte) 5);
        });

        manager.createOrUpdateEntity(id, "second", late.getCenter(), late);

        assertEquals(Set.of(), ids(manager.foundByBoundsHolding(early.getCenter())), "the bounds replaced");
        assertEquals(Set.of(id), ids(manager.foundByBoundsHolding(late.getCenter())), "the bounds it has");
    }

    private static Set<LongEntityID> walk(EntityManager<?, LongEntityID, String> manager, Set<LongEntityID> among,
                                          Point3f p) {
        return among.stream()
                    .filter(id -> manager.getEntityBounds(id).intersectsCube(p.x, p.y, p.z, 0))
                    .collect(Collectors.toSet());
    }

    private static Set<LongEntityID> ids(List<BoxGrid.Box<LongEntityID>> boxes) {
        return boxes.stream().map(BoxGrid.Box::id).collect(Collectors.toSet());
    }
}
