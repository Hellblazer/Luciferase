/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.octree;

import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.performance.SpatialIndexMemoryPerformanceTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;

/**
 * Octree-specific memory performance tests
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
@DisplayName("Octree Memory Performance Tests")
public class OctreeMemoryPerformanceTest extends SpatialIndexMemoryPerformanceTest<MortonKey, LongEntityID, String> {

    @Override
    protected SequentialLongIDGenerator createIDGenerator() {
        return new SequentialLongIDGenerator();
    }

    @Override
    protected SpatialIndex<MortonKey, LongEntityID, String> createSpatialIndex(VolumeBounds bounds, int maxDepth) {
        return new Octree<>(createIDGenerator());
    }

    @Override
    protected String createTestContent(int entityIndex) {
        return "Entity-" + entityIndex;
    }

    @Override
    protected String getImplementationName() {
        return "Octree";
    }
}
