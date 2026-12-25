// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import javax.vecmath.Point3f;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A box that holds every position of the entities of an {@link EntityManager}. A position is covered before it is
 * written, so no reader sees one outside it. A removal or a move of a position on a face of the box may leave it larger
 * than need be: it is then loose, and is worked out again from the entities once it has been read or written as many
 * times as there are entities, so that the work is constant per read and write. A NaN coordinate does not grow it, and
 * no query by position matches such an entity.
 *
 * @author hal.hildebrand
 */
final class PositionExtent {

    private record Box(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        private static final Box NONE = new Box(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
                                                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                                                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);

        private boolean holds(Point3f p) {
            return p.x >= minX && p.x <= maxX && p.y >= minY && p.y <= maxY && p.z >= minZ && p.z <= maxZ;
        }

        private boolean touches(Point3f p) {
            return p.x == minX || p.x == maxX || p.y == minY || p.y == maxY || p.z == minZ || p.z == maxZ;
        }

        private Box with(Point3f p) {
            // comparisons, not Math.min: a NaN then leaves the side as it is
            return new Box(p.x < minX ? p.x : minX, p.y < minY ? p.y : minY, p.z < minZ ? p.z : minZ,
                           p.x > maxX ? p.x : maxX, p.y > maxY ? p.y : maxY, p.z > maxZ ? p.z : maxZ);
        }
    }

    private volatile Box     box   = Box.NONE;
    private volatile boolean loose = false;
    // Reads and writes since the box became loose
    private final AtomicLong owed = new AtomicLong();
    // A write shares it from the cover to the write; working the box out again, or emptying it, is done alone
    private final ReentrantReadWriteLock writers = new ReentrantReadWriteLock();

    /** Cover {@code to} before it is written over {@code from}, null for a new entity; {@link #wrote} follows. */
    void writing(Point3f from, Point3f to) {
        writers.readLock().lock();
        var covered = false;
        try {
            if (from != null && !from.equals(to)) {
                left(from);
            }
            cover(to);
            covered = true;
        } finally {
            if (!covered) {
                writers.readLock().unlock();
            }
        }
    }

    void wrote() {
        writers.readLock().unlock();
    }

    /** Run {@code write}, which publishes an entity, without the box being worked out in the middle of it. */
    void holding(Runnable write) {
        writers.readLock().lock();
        try {
            write.run();
        } finally {
            writers.readLock().unlock();
        }
    }

    /** An entity has left {@code position}, moved or removed. */
    void left(Point3f position) {
        if (box.touches(position)) {
            loose = true;
        }
        if (loose) {
            owed.incrementAndGet();
        }
    }

    /** Run {@code removal}, which removes every entity, and empty the box. */
    void emptying(Runnable removal) {
        writers.writeLock().lock();
        try {
            removal.run();
            box = Box.NONE;
            loose = false;
            owed.set(0);
        } finally {
            writers.writeLock().unlock();
        }
    }

    private void cover(Point3f position) {
        if (box.holds(position)) {
            return;
        }
        synchronized (this) {
            box = box.with(position);
        }
    }

    /** The box, or null when it holds no position. {@code entities} are those of the manager. */
    EntityBounds bounds(Map<?, ? extends Entity<?, ?>> entities) {
        if (loose && owed.incrementAndGet() >= entities.size()) {
            tighten(entities);
        }
        var seen = box;
        return seen.equals(Box.NONE) ? null : new EntityBounds(new Point3f(seen.minX, seen.minY, seen.minZ),
                                                               new Point3f(seen.maxX, seen.maxY, seen.maxZ));
    }

    private void tighten(Map<?, ? extends Entity<?, ?>> entities) {
        // A write under way: a later read tries again
        if (!writers.writeLock().tryLock()) {
            return;
        }
        try {
            var next = Box.NONE;
            for (var entity : entities.values()) {
                next = next.with(entity.getPosition());
            }
            box = next;
            loose = false;
            owed.set(0);
        } finally {
            writers.writeLock().unlock();
        }
    }
}
