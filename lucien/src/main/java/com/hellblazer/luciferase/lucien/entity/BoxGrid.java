/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.entity;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

/**
 * A record of boxes, each with a level, that answers which of them hold a point by looking at the ones near it.
 * <p>
 * The boxes are kept on a hierarchy of uniform grids, the cells of grid g having side 2^g. A box goes on the grid with
 * the smallest cell no shorter than its longest side, into every cell of that grid it meets: two a side, or three where
 * the length of a side rounds down to the cell's. A point is in one cell of each grid, so a query reads one cell for
 * each grid that has a box. A cell holds a lone box as it is, up to {@value #FEW} in an array that each write replaces, and
 * more in a map. A box no grid takes (a coordinate that is not finite or is past 2^30 cells, a side past 2^30) is
 * looked at by every query, and a point with a coordinate that is not finite looks at every box.
 * <p>
 * The corners of a box given here must not change, and its {@link EntityBounds#intersectsCube} must not hold a point
 * outside them.
 * <p>
 * Thread safe. A query that runs beside a write sees the record as it was before or after it, never between.
 *
 * @param <ID> the entity identifier type
 * @author hal.hildebrand
 */
final class BoxGrid<ID> {

    /** A recorded box; {@code bounds} is null for one recorded before its entity has any. */
    record Box<ID>(ID id, byte level, EntityBounds bounds) {
    }

    private static final int GRIDS = 31;
    // Cell indices are kept short of the ends of an int, so that a walk over them cannot wrap
    private static final int FAR   = 1 << 30;
    // The boxes a cell holds in an array, past which it takes a map
    private static final int FEW   = 8;

    private record Cell(int grid, int x, int y, int z) {
        @Override
        public int hashCode() {
            var h = x * 0x9E3779B97F4A7C15L ^ y * 0xC2B2AE3D27D4EB4FL ^ z * 0x165667B19E3779F9L ^ grid;
            return (int) (h ^ (h >>> 32));
        }
    }

    /** The cells of one grid that a box meets, the ends included. */
    private record Span(int grid, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        void forEach(Consumer<Cell> action) {
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        action.accept(new Cell(grid, x, y, z));
                    }
                }
            }
        }
    }

    private final Map<ID, Box<ID>>    boxes    = new ConcurrentHashMap<>();
    // A Box, a Box[] or a Map<ID, Box>: most cells hold one or a few, and a map in each would cost several times as much
    private final Map<Cell, Object>   cells    = new ConcurrentHashMap<>();
    private final Map<ID, Box<ID>>    anywhere = new ConcurrentHashMap<>(); // the boxes no grid takes
    private final int[]               onGrid   = new int[GRIDS];            // guarded by the write lock
    private final StampedLock         lock     = new StampedLock();
    private volatile int              occupied;                             // a bit for each grid with a box

    boolean isEmpty() {
        return boxes.isEmpty();
    }

    /** The ids of the recorded boxes; a live, unmodifiable view. */
    Set<ID> ids() {
        return Collections.unmodifiableSet(boxes.keySet());
    }

    /** The level the box of {@code id} is recorded at, or -1 if none is. */
    byte level(ID id) {
        var box = boxes.get(id);
        return box == null ? -1 : box.level();
    }

    /** Record the box, or record it anew. */
    void put(ID id, byte level, EntityBounds bounds) {
        var stamp = lock.writeLock();
        try {
            place(new Box<>(id, level, bounds));
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Give the box its new bounds, if it is recorded. */
    void rebound(ID id, EntityBounds bounds) {
        if (!boxes.containsKey(id)) {
            return;
        }
        var stamp = lock.writeLock();
        try {
            // Read again under the lock: a removal that came first must not be undone
            var box = boxes.get(id);
            if (box != null && box.bounds() != bounds) {
                place(new Box<>(id, box.level(), bounds));
            }
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    void remove(ID id) {
        if (!boxes.containsKey(id)) {
            return;
        }
        var stamp = lock.writeLock();
        try {
            var box = boxes.remove(id);
            if (box != null) {
                unplace(box);
            }
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    void clear() {
        var stamp = lock.writeLock();
        try {
            boxes.clear();
            cells.clear();
            anywhere.clear();
            Arrays.fill(onGrid, 0);
            occupied = 0;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** The recorded boxes that hold {@code point}, the faces of a box included. */
    List<Box<ID>> holding(Point3f point) {
        if (boxes.isEmpty()) {
            return List.of();
        }
        var stamp = lock.tryOptimisticRead();
        var found = find(point);
        if (lock.validate(stamp)) {
            return found;
        }
        stamp = lock.readLock();
        try {
            return find(point);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    private List<Box<ID>> find(Point3f point) {
        var found = new ArrayList<Box<ID>>();
        // Of the values that are not finite, only a sum of them is not finite itself: a float sum in double cannot
        // overflow
        if (!Double.isFinite((double) point.x + point.y + point.z)) {
            test(boxes, point, found);
            return found;
        }
        for (var grids = occupied; grids != 0; grids &= grids - 1) {
            var grid = Integer.numberOfTrailingZeros(grids);
            var held = cells.get(new Cell(grid, cell(point.x, grid), cell(point.y, grid), cell(point.z, grid)));
            if (held instanceof Box<?> lone) {
                test(cast(lone), point, found);
            } else if (held instanceof Box<?>[] few) {
                for (var box : few) {
                    test(cast(box), point, found);
                }
            } else if (held != null) {
                test(many(held), point, found);
            }
        }
        test(anywhere, point, found);
        return found;
    }

    private void test(Map<ID, Box<ID>> candidates, Point3f point, List<Box<ID>> found) {
        for (var box : candidates.values()) {
            test(box, point, found);
        }
    }

    private void test(Box<ID> box, Point3f point, List<Box<ID>> found) {
        var bounds = box.bounds();
        if (bounds != null && bounds.intersectsCube(point.x, point.y, point.z, 0)) {
            found.add(box);
        }
    }

    /** What a cell holds once {@code box}, which it does not hold, is added to {@code held}. */
    private Object with(Object held, Box<ID> box) {
        if (held instanceof Box<?> lone) {
            return new Box<?>[] { lone, box };
        }
        if (held instanceof Box<?>[] few) {
            if (few.length < FEW) {
                var more = Arrays.copyOf(few, few.length + 1);
                more[few.length] = box;
                return more;
            }
            var many = new ConcurrentHashMap<ID, Box<ID>>();
            for (var other : few) {
                many.put(cast(other).id(), cast(other));
            }
            many.put(box.id(), box);
            return many;
        }
        many(held).put(box.id(), box);
        return held;
    }

    /** What a cell holds once the box of {@code id} is taken from {@code held}; null when that leaves it empty. */
    private Object without(Object held, ID id) {
        if (held instanceof Box<?> lone) {
            return lone.id().equals(id) ? null : lone;
        }
        if (held instanceof Box<?>[] few) {
            for (int i = 0; i < few.length; i++) {
                if (few[i].id().equals(id)) {
                    if (few.length == 2) {
                        return few[1 - i];
                    }
                    var fewer = Arrays.copyOf(few, few.length - 1);
                    if (i < fewer.length) {
                        fewer[i] = few[fewer.length];
                    }
                    return fewer;
                }
            }
            return few;
        }
        var many = many(held);
        many.remove(id);
        return many.isEmpty() ? null : many;
    }

    @SuppressWarnings("unchecked")
    private Box<ID> cast(Box<?> box) {
        return (Box<ID>) box;
    }

    @SuppressWarnings("unchecked")
    private Map<ID, Box<ID>> many(Object held) {
        return (Map<ID, Box<ID>>) held;
    }

    /** The index on the grid of the cell of {@code coordinate}; it never decreases as the coordinate grows. */
    private static int cell(float coordinate, int grid) {
        return (int) Math.floor(Math.scalb((double) coordinate, -grid));
    }

    /** The cells the box goes into, or null when no grid takes it. */
    private static Span span(EntityBounds bounds) {
        double minX = bounds.getMinX(), minY = bounds.getMinY(), minZ = bounds.getMinZ();
        double maxX = bounds.getMaxX(), maxY = bounds.getMaxY(), maxZ = bounds.getMaxZ();
        if (!Double.isFinite(minX + minY + minZ + maxX + maxY + maxZ)) {
            return null;
        }
        var side = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        var grid = side <= 1 ? 0 : Math.getExponent(side) + (Math.scalb(1.0, Math.getExponent(side)) < side ? 1 : 0);
        if (grid >= GRIDS) {
            return null;
        }
        var scale = Math.scalb(1.0, -grid);
        var furthest = Math.max(Math.max(Math.abs(minX), Math.abs(maxX)), Math.max(
        Math.max(Math.abs(minY), Math.abs(maxY)), Math.max(Math.abs(minZ), Math.abs(maxZ))));
        if (furthest * scale >= FAR) {
            return null;
        }
        return new Span(grid, cell(bounds.getMinX(), grid), cell(bounds.getMinY(), grid), cell(bounds.getMinZ(), grid),
                        cell(bounds.getMaxX(), grid), cell(bounds.getMaxY(), grid), cell(bounds.getMaxZ(), grid));
    }

    private void place(Box<ID> box) {
        var old = boxes.put(box.id(), box);
        if (old != null) {
            unplace(old);
        }
        if (box.bounds() == null) {
            return;
        }
        var span = span(box.bounds());
        if (span == null) {
            anywhere.put(box.id(), box);
            return;
        }
        span.forEach(cell -> cells.merge(cell, box, (held, added) -> with(held, box)));
        if (onGrid[span.grid()]++ == 0) {
            occupied |= 1 << span.grid();
        }
    }

    private void unplace(Box<ID> box) {
        if (box.bounds() == null) {
            return;
        }
        var span = span(box.bounds());
        if (span == null) {
            anywhere.remove(box.id());
            return;
        }
        span.forEach(cell -> cells.computeIfPresent(cell, (c, held) -> without(held, box.id())));
        if (--onGrid[span.grid()] == 0) {
            occupied &= ~(1 << span.grid());
        }
    }
}
