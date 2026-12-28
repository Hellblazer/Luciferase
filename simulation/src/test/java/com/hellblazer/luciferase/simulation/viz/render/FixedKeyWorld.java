/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import javax.vecmath.Point3f;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A facade whose occupied and visible keys are exactly those given, in order, whatever the level or frustum asked for.
 */
final class FixedKeyWorld implements SpatialIndexFacade {

    /** A level 11 key: its 66 bits do not fit the frame's 8 byte key field. */
    static final SpatialKey<?> UNCARRIABLE = TetreeKey.create((byte) 11, 5L, 1L);
    static final SpatialKey<?> CARRIABLE   = new MortonKey(7L, (byte) 4);

    private final Set<SpatialKey<?>> keys;

    FixedKeyWorld(SpatialKey<?>... keys) {
        this.keys = new LinkedHashSet<>(Arrays.asList(keys));
    }

    @Override
    public void put(long entityId, Point3f position) {
    }

    @Override
    public void move(long entityId, Point3f newPosition) {
    }

    @Override
    public void remove(long entityId) {
    }

    @Override
    public Set<SpatialKey<?>> keysContaining(Point3f point, int minLevel, int maxLevel) {
        return keys;
    }

    @Override
    public List<Point3f> positionsAt(SpatialKey<?> key) {
        return List.of();
    }

    @Override
    public Set<SpatialKey<?>> keysVisible(Frustum3D frustum, int level) {
        return keys;
    }

    @Override
    public Set<SpatialKey<?>> allOccupiedKeys(int level) {
        return keys;
    }

    @Override
    public int entityCount() {
        return 0;
    }
}
