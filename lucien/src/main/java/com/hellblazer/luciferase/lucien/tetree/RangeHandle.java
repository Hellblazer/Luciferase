/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.VolumeBounds;

import java.util.Iterator;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * A handle representing a spatial range that defers key generation until needed.
 * This provides a first-class object for spatial ranges without materializing all keys.
 *
 * @author hal.hildebrand
 */
public class RangeHandle {
    
    private final VolumeBounds bounds;
    private final boolean includeIntersecting;
    private final byte level;
    private final Tet rootTet;
    
    /**
     * Create a range handle for the given spatial bounds.
     *
     * @param rootTet The root tetrahedron context; the query is over the whole domain whichever it is
     * @param bounds The spatial bounds of the range
     * @param includeIntersecting Whether to include intersecting tetrahedra
     * @param level The level of the tetrahedra, 0 to 21
     * @throws IllegalArgumentException if the level is out of that range
     */
    public RangeHandle(Tet rootTet, VolumeBounds bounds, boolean includeIntersecting, byte level) {
        this.rootTet = Objects.requireNonNull(rootTet, "Root tetrahedron cannot be null");
        this.bounds = Objects.requireNonNull(bounds, "Bounds cannot be null");
        this.includeIntersecting = includeIntersecting;
        if (level < 0 || level > Constants.getMaxRefinementLevel()) {
            throw new IllegalArgumentException("Level out of range: " + level);
        }
        this.level = level;
    }
    
    /**
     * Create a range handle from a Spatial volume.
     *
     * @param rootTet The root tetrahedron context
     * @param volume The spatial volume
     * @param includeIntersecting Whether to include intersecting tetrahedra
     * @param level The target level for the query
     * @return A new range handle, or null if volume cannot be bounded
     */
    public static RangeHandle from(Tet rootTet, Spatial volume, boolean includeIntersecting, byte level) {
        var bounds = VolumeBounds.from(volume);
        if (bounds == null) {
            return null;
        }
        return new RangeHandle(rootTet, bounds, includeIntersecting, level);
    }
    
    /**
     * Check if any tetrahedron exists in this range.
     * This is optimized for early termination.
     *
     * @return true if at least one tetrahedron exists in the range
     */
    public boolean exists() {
        return stream().findAny().isPresent();
    }
    
    /**
     * Check if any tetrahedron in this range matches the predicate.
     *
     * @param predicate The test predicate
     * @return true if any tetrahedron matches
     */
    public boolean anyMatch(Predicate<TetreeKey<? extends TetreeKey<?>>> predicate) {
        return stream().anyMatch(predicate);
    }
    
    /**
     * Count the number of tetrahedra in this range.
     * Note: This requires iterating through all keys.
     *
     * @return The count of tetrahedra
     */
    public long count() {
        return stream().count();
    }
    
    /**
     * Get the first tetrahedron of {@link #stream()}.
     *
     * @return The first key, or null if range is empty
     */
    public TetreeKey<? extends TetreeKey<?>> first() {
        return stream().findFirst().orElse(null);
    }
    
    /**
     * The tetrahedra of this handle's level, over the whole domain, that meet the bounds, or with
     * {@code includeIntersecting} false those that lie inside them. Both are closed: a tetrahedron that touches the
     * bounds meets them. At level 0 the root's key stands for the whole cube.
     *
     * @return a lazy stream of their keys, depth first from the root tetrahedra, which is not SFC order
     */
    public Stream<TetreeKey<? extends TetreeKey<?>>> stream() {
        Stream<TetreeKey<? extends TetreeKey<?>>> meeting = Tet.keysMeeting(bounds, level).map(key -> key);
        return includeIntersecting ? meeting : meeting.filter(this::isInside);
    }

    private boolean isInside(TetreeKey<?> key) {
        if (key.getLevel() == 0) {
            var top = Constants.lengthAtLevel((byte) 0);
            return bounds.minX() <= 0 && bounds.minY() <= 0 && bounds.minZ() <= 0 && bounds.maxX() >= top
            && bounds.maxY() >= top && bounds.maxZ() >= top;
        }
        // a tetrahedron is in the box when its vertices are
        for (var v : Tet.tetrahedron(key).coordinates()) {
            if (v.x < bounds.minX() || v.x > bounds.maxX() || v.y < bounds.minY() || v.y > bounds.maxY()
            || v.z < bounds.minZ() || v.z > bounds.maxZ()) {
                return false;
            }
        }
        return true;
    }
    
    /**
     * Get a lazy iterator over all tetrahedra in this range.
     *
     * @return A lazy iterator
     */
    public Iterator<TetreeKey<? extends TetreeKey<?>>> iterator() {
        return stream().iterator();
    }
    
    /**
     * Split this range handle into multiple handles for parallel processing, by cutting the bounds across their
     * longest side. With intersecting tetrahedra the parts together meet what the whole meets, and a tetrahedron at a
     * cut is met by both its sides. Without them, a tetrahedron that crosses a cut is in neither part.
     *
     * @param parts The number of parts to split into
     * @return An array of range handles
     */
    public RangeHandle[] split(int parts) {
        if (parts <= 1) {
            return new RangeHandle[] { this };
        }
        
        // Simple spatial splitting based on bounds
        float xRange = bounds.maxX() - bounds.minX();
        float yRange = bounds.maxY() - bounds.minY();
        float zRange = bounds.maxZ() - bounds.minZ();
        
        // Split along the longest dimension
        RangeHandle[] handles = new RangeHandle[parts];
        
        if (xRange >= yRange && xRange >= zRange) {
            // Split along X
            float step = xRange / parts;
            for (int i = 0; i < parts; i++) {
                float minX = bounds.minX() + i * step;
                float maxX = (i == parts - 1) ? bounds.maxX() : bounds.minX() + (i + 1) * step;
                var subBounds = new VolumeBounds(minX, bounds.minY(), bounds.minZ(), maxX, bounds.maxY(),
                                               bounds.maxZ());
                handles[i] = new RangeHandle(rootTet, subBounds, includeIntersecting, level);
            }
        } else if (yRange >= zRange) {
            // Split along Y
            float step = yRange / parts;
            for (int i = 0; i < parts; i++) {
                float minY = bounds.minY() + i * step;
                float maxY = (i == parts - 1) ? bounds.maxY() : bounds.minY() + (i + 1) * step;
                var subBounds = new VolumeBounds(bounds.minX(), minY, bounds.minZ(), bounds.maxX(), maxY,
                                               bounds.maxZ());
                handles[i] = new RangeHandle(rootTet, subBounds, includeIntersecting, level);
            }
        } else {
            // Split along Z
            float step = zRange / parts;
            for (int i = 0; i < parts; i++) {
                float minZ = bounds.minZ() + i * step;
                float maxZ = (i == parts - 1) ? bounds.maxZ() : bounds.minZ() + (i + 1) * step;
                var subBounds = new VolumeBounds(bounds.minX(), bounds.minY(), minZ, bounds.maxX(), bounds.maxY(),
                                               maxZ);
                handles[i] = new RangeHandle(rootTet, subBounds, includeIntersecting, level);
            }
        }
        
        return handles;
    }
    
    /**
     * Estimate the number of tetrahedra in this range without iterating: six for each cell of the level that the closed
     * bounds meet, a cell they only touch included, and one for the root at level 0. It is never less than
     * {@link #count()}, and for intersecting tetrahedra never more than six times it.
     *
     * @return the estimate; {@code Long.MAX_VALUE} when it is that or more
     */
    public long estimateSize() {
        var cell = (double) Constants.lengthAtLevel(level);
        var last = (1L << level) - 1;
        var cells = cellsMet(bounds.minX(), bounds.maxX(), cell, last);
        var y = cellsMet(bounds.minY(), bounds.maxY(), cell, last);
        var z = cellsMet(bounds.minZ(), bounds.maxZ(), cell, last);
        if (level == 0) {
            return cells * y * z;
        }
        for (var factor : new long[] { y, z, 6 }) {
            cells = factor != 0 && cells > Long.MAX_VALUE / factor ? Long.MAX_VALUE : cells * factor;
        }
        return cells;
    }

    /** How many of the cells 0 to {@code last} along an axis the closed interval meets. */
    private static long cellsMet(float min, float max, double cell, long last) {
        var top = (double) Constants.lengthAtLevel((byte) 0);
        if (max < 0 || min > top) {
            return 0;
        }
        // Both ends are brought into the domain before they are divided: one far outside it saturates the long, and
        // the -1 then wraps round. A cell is closed, so one that ends where the interval starts meets it
        var from = Math.max(0, (long) Math.ceil(Math.max(min, 0.0) / cell) - 1);
        var to = Math.min(last, (long) Math.floor(Math.min(max, top) / cell));
        return Math.max(0, to - from + 1);
    }
    
    /**
     * Get the spatial bounds of this range.
     *
     * @return The volume bounds
     */
    public VolumeBounds getBounds() {
        return bounds;
    }
    
    /**
     * Get the query level.
     *
     * @return The level
     */
    public byte getLevel() {
        return level;
    }
    
    /**
     * Check if this range includes intersecting tetrahedra.
     *
     * @return true if intersecting tetrahedra are included
     */
    public boolean isIncludeIntersecting() {
        return includeIntersecting;
    }
}
