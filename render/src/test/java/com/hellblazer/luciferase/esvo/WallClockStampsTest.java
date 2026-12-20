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
package com.hellblazer.luciferase.esvo;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.gpu.GPUVendor;
import com.hellblazer.luciferase.esvo.gpu.report.MultiVendorConsistencyReport;
import com.hellblazer.luciferase.esvo.gpu.report.PerformanceBaseline;
import com.hellblazer.luciferase.esvt.io.ESVTMetadata;
import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Classes that stamp a wall-clock time or time a build take it from the injected clock (Luciferase-c79fg).
 */
@Timeout(60)
class WallClockStampsTest {

    private static final long EPOCH_MS = 1_700_000_000_000L;

    private static LocalDateTime local(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault());
    }

    @Test
    void dagBuildDurationIsTheClockStep() {
        var octree = new ESVOOctreeData(1024);
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0);
        octree.setNode(0, root);

        var dag = DAGBuilder.from(octree).withClock(SteppingClock.nanos(3_000_000L)).build();

        assertEquals(Duration.ofMillis(3), dag.getMetadata().buildTime());
    }

    @Test
    void dagBuilderRejectsANullClock() {
        var builder = DAGBuilder.from(new ESVOOctreeData(1024));
        assertThrows(NullPointerException.class, () -> builder.withClock(null));
    }

    @Test
    void esvtMetadataCreationTimeIsTheClockTime() {
        assertEquals(EPOCH_MS, new ESVTMetadata(new TestClock(EPOCH_MS)).getCreationTime());
    }

    @Test
    void consistencyReportIsStampedWithTheClockTime() {
        var report = new MultiVendorConsistencyReport(new TestClock(EPOCH_MS));

        var stamp = local(EPOCH_MS).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertTrue(report.generateReport().contains("**Generated**: " + stamp), report.generateReport());
    }

    @Test
    void performanceBaselineDefaultTimestampIsTheClockTime() {
        var baseline = PerformanceBaseline.builder(new TestClock(EPOCH_MS)).vendor(GPUVendor.NVIDIA).build();

        assertEquals(local(EPOCH_MS), baseline.timestamp());
    }
}
