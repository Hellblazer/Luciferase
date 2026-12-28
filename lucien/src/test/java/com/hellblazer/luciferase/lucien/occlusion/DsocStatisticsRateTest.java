package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * How DSOCPerformanceTest reads a statistics rate. That class is tagged, so this checks the path in the default run:
 * before a frame has run the snapshot carries no rate keys (Luciferase-zxgkf).
 */
class DsocStatisticsRateTest {

    @Test
    void rateOfASceneThatRanNoFrameReadsAsZero() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true), 256, 256);

        var stats = octree.getDSOCStatistics();

        assertFalse(stats.containsKey("entityOcclusionRate"), stats.toString());
        assertEquals(0.0, DSOCPerformanceTest.rate(stats, "entityOcclusionRate"));
        assertEquals(0.0, DSOCPerformanceTest.rate(stats, "tbvHitRate"));
    }
}
