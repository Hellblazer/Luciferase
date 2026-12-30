/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.migration;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.migration.SpatialIndexConverter.EntityData;
import com.hellblazer.luciferase.lucien.migration.SpatialIndexConverter.SpatialIndexType;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A converted index keeps its source's clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class SpatialIndexConverterClockTest {

    private final SequentialLongIDGenerator ids   = new SequentialLongIDGenerator();
    private final TestClock                 clock = new TestClock(1_000);

    private static final SpatialIndexConverter.ProgressCallback QUIET = new SpatialIndexConverter.ProgressCallback() {
        @Override
        public void onProgress(int processed, int total) {
        }

        @Override
        public void onComplete(int total) {
        }
    };

    @AfterEach
    void restoreTheConverterClock() {
        SpatialIndexConverter.setClock(Clock.system());
    }

    private Octree<LongEntityID, String> octree() {
        var octree = new Octree<LongEntityID, String>(ids);
        octree.setClock(clock);
        octree.insert(new Point3f(10, 10, 10), (byte) 5, "a");
        return octree;
    }

    private Tetree<LongEntityID, String> tetree() {
        var tetree = new Tetree<LongEntityID, String>(ids);
        tetree.setClock(clock);
        tetree.insert(new Point3f(10, 10, 10), (byte) 5, "a");
        return tetree;
    }

    @Test
    void anOctreeConvertedToATetreeKeepsItsClock() {
        assertSame(clock, SpatialIndexConverter.octreeToTetree(octree(), ids).getClock());
    }

    @Test
    void aTetreeConvertedToAnOctreeKeepsItsClock() {
        assertSame(clock, SpatialIndexConverter.tetreeToOctree(tetree(), ids).getClock());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aConversionWithProgressKeepsTheSourceClock() {
        var toTetree = (Tetree<LongEntityID, String>) SpatialIndexConverter.convertWithProgress(
        octree(), SpatialIndexType.TETREE, ids, QUIET);
        var toOctree = (Octree<LongEntityID, String>) SpatialIndexConverter.convertWithProgress(
        tetree(), SpatialIndexType.OCTREE, ids, QUIET);

        assertSame(clock, toTetree.getClock());
        assertSame(clock, toOctree.getClock());
    }

    @Test
    @SuppressWarnings("unchecked")
    void anIndexBuiltFromAListTakesTheClockItIsGiven() {
        var octree = (Octree<LongEntityID, String>) SpatialIndexConverter.batchConvert(oneEntity(), null,
                                                                                       SpatialIndexType.OCTREE, ids,
                                                                                       (byte) 5, 10, clock);
        var tetree = (Tetree<LongEntityID, String>) SpatialIndexConverter.batchConvert(oneEntity(), null,
                                                                                       SpatialIndexType.TETREE, ids,
                                                                                       (byte) 5, 10, clock);

        assertSame(clock, octree.getClock());
        assertSame(clock, tetree.getClock());
        assertThrows(IllegalArgumentException.class,
                     () -> SpatialIndexConverter.batchConvert(oneEntity(), null, SpatialIndexType.OCTREE, ids,
                                                              (byte) 5, 10, Clock.fixed(5)));
    }

    /** The form that takes no clock still follows the static setter. */
    @Test
    @SuppressWarnings("unchecked")
    void anIndexBuiltWithoutAClockTakesTheConverterClock() {
        SpatialIndexConverter.setClock(clock);

        var octree = (Octree<LongEntityID, String>) SpatialIndexConverter.batchConvert(oneEntity(), null,
                                                                                       SpatialIndexType.OCTREE, ids,
                                                                                       (byte) 5, 10);

        assertSame(clock, octree.getClock());
        assertThrows(IllegalArgumentException.class, () -> SpatialIndexConverter.setClock(Clock.fixed(5)));
    }

    private static List<EntityData<LongEntityID, String>> oneEntity() {
        return List.of(new EntityData<>(new LongEntityID(1), new Point3f(10, 10, 10), (byte) 5, "a"));
    }
}
