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
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * analyzeBatch bounds seeding: a running maximum must start at -infinity, not at Float.MIN_VALUE
 * (the smallest positive float).
 */
public class BulkOperationProcessorAnalyzeBatchTest {

    @Test
    public void analyzeBatchAllAtOriginReportsZeroMax() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var processor = new BulkOperationProcessor<MortonKey, LongEntityID, String>(octree);

        List<BulkOperationProcessor.SfcEntity<MortonKey, String>> entities = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            entities.add(new BulkOperationProcessor.SfcEntity<>(i, MortonKey.getRoot(), new Point3f(0, 0, 0), "e" + i));
        }

        var analysis = processor.analyzeBatch(entities);

        assertEquals(0.0f, analysis.minX);
        assertEquals(0.0f, analysis.minY);
        assertEquals(0.0f, analysis.minZ);
        assertEquals(0.0f, analysis.maxX, "max of all-zero x must be 0, not Float.MIN_VALUE");
        assertEquals(0.0f, analysis.maxY, "max of all-zero y must be 0, not Float.MIN_VALUE");
        assertEquals(0.0f, analysis.maxZ, "max of all-zero z must be 0, not Float.MIN_VALUE");
    }

    @Test
    public void analyzeBatchEmptyReturnsDefaultAnalysis() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var processor = new BulkOperationProcessor<MortonKey, LongEntityID, String>(octree);

        var analysis = processor.analyzeBatch(new ArrayList<>());

        assertEquals(0, analysis.entityCount);
        assertEquals(0.0f, analysis.maxX);
        assertEquals(0.0f, analysis.minX);
    }
}
