/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.performance;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The arithmetic of PerformanceMetrics and the point counts and bounds of SpatialDistribution.
 *
 * @author hal.hildebrand
 */
class PerformanceMetricsTest {

    @Test
    @DisplayName("Test PerformanceMetrics calculations")
    void testPerformanceMetrics() {
        PerformanceMetrics metrics = new PerformanceMetrics("test_operation", 1000, // entity count
                                                            5_000_000_000L, // 5 seconds in nanos
                                                            10_485_760L, // 10 MB in bytes
                                                            null);

        assertEquals(5000.0, metrics.getElapsedMillis(), 0.01);
        assertEquals(5.0, metrics.getElapsedSeconds(), 0.01);
        assertEquals(200.0, metrics.getOperationsPerSecond(), 0.01);
        assertEquals(5_000_000.0, metrics.getNanosPerOperation(), 0.01);
        assertEquals(10485.76, metrics.getMemoryPerEntity(), 0.01);
        assertEquals(10.0, metrics.getMemoryUsedMB(), 0.01);
    }

    /** The memory benchmarks pass no extra metrics, and exportToCSV reads the map (Luciferase-zxgkf). */
    @Test
    @DisplayName("Metrics without an additional map export to CSV")
    void testExportWithoutAdditionalMetrics(@TempDir Path dir) throws IOException {
        var csv = dir.resolve("metrics.csv");

        PerformanceMetrics.exportToCSV(List.of(new PerformanceMetrics("memory_dense", 10, 0, 1024, null)), csv);

        var lines = Files.readAllLines(csv);
        assertEquals(2, lines.size());
        assertTrue(lines.get(1).startsWith("memory_dense,10,"), lines.get(1));
        assertTrue(lines.get(1).endsWith(",Unknown"), lines.get(1));
    }

    @Test
    @DisplayName("Test SpatialDistribution generation")
    void testSpatialDistributions() {
        com.hellblazer.luciferase.lucien.VolumeBounds bounds = new com.hellblazer.luciferase.lucien.VolumeBounds(0, 0,
                                                                                                                 0, 100,
                                                                                                                 100,
                                                                                                                 100);

        for (SpatialDistribution dist : SpatialDistribution.values()) {
            var points = dist.generate(100, bounds);
            assertEquals(100, points.size(), "Should generate exact number of points");

            // Verify all points are within bounds
            for (var point : points) {
                assertTrue(point.x >= bounds.minX() && point.x <= bounds.maxX(),
                           "X coordinate should be within bounds");
                assertTrue(point.y >= bounds.minY() && point.y <= bounds.maxY(),
                           "Y coordinate should be within bounds");
                assertTrue(point.z >= bounds.minZ() && point.z <= bounds.maxZ(),
                           "Z coordinate should be within bounds");
            }

            System.out.println(dist + " distribution generated " + points.size() + " points successfully");
        }
    }
}
