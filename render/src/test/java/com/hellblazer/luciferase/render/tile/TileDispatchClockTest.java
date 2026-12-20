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
package com.hellblazer.luciferase.render.tile;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.esvo.cpu.ESVOCPUTraversal.OctreeNode;
import com.hellblazer.luciferase.esvo.gpu.beam.Ray;
import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The tile dispatchers and the CPU renderer time their work with the injected Clock (Luciferase-c79fg). Each test
 * advances a TestClock from inside the kernel executor, so the expected span is exactly what the executor consumed.
 */
@Timeout(60)
class TileDispatchClockTest {

    private static final int SIZE = 16;

    @Test
    void tileBasedDispatchTimeIsTheTimeTheKernelTook() {
        var clock = new TestClock(2_000L);
        var dispatcher = new TileBasedDispatcher(TileConfiguration.from(SIZE, SIZE, SIZE), 0.7,
                                                 (rays, dag) -> 0.9, (rays, indices, dag, coherence) -> null, clock);
        var executor = new AdvancingExecutor(clock, 5L, 0L, 0L);

        var metrics = dispatcher.dispatchFrame(rays(SIZE), SIZE, SIZE, null, executor);

        assertEquals(5_000_000L, metrics.dispatchTimeNs());
        assertEquals(1, executor.batchCalls);
    }

    @Test
    void hybridDispatchSplitsTimeIntoTheGpuAndCpuPhases() {
        var clock = new TestClock(2_000L);
        // 2 x 2 tiles: the first two coherence readings are high (GPU batch), the other two low (CPU).
        var calls = new AtomicInteger();
        HybridTileDispatcher.CoherenceAnalyzer analyzer = (rays, dag) -> calls.getAndIncrement() < 2 ? 0.95 : 0.1;
        var dispatcher = new HybridTileDispatcher(TileConfiguration.from(2 * SIZE, 2 * SIZE, SIZE),
                                                  HybridTileDispatcher.HybridConfig.defaults(), analyzer,
                                                  (rays, indices, dag, coherence) -> null, clock);
        var executor = new AdvancingExecutor(clock, 7L, 0L, 11L);

        var metrics = dispatcher.dispatchFrame(rays(2 * SIZE), 2 * SIZE, 2 * SIZE, null, executor);

        assertEquals(2, metrics.gpuBatchTiles());
        assertEquals(2, metrics.cpuTiles());
        assertEquals(14_000_000L, metrics.gpuTimeNs(), "two batch kernels of 7 ms");
        assertEquals(22_000_000L, metrics.cpuTimeNs(), "two CPU kernels of 11 ms");
        assertEquals(36_000_000L, metrics.dispatchTimeNs());
    }

    @Test
    void cpuRendererAccumulatesTheClockInterval() {
        var steppingNs = 1_500L;
        var nodes = new OctreeNode[9];
        nodes[0] = new OctreeNode(0xFF | (1 << 8), 0);
        for (int i = 1; i < 9; i++) {
            nodes[i] = new OctreeNode(0, 1);
        }
        var renderer = new ESVOCPURenderer(nodes, new float[] {0, 0, 0}, new float[] {1, 1, 1}, 8, 2.0,
                                           SteppingClock.nanos(steppingNs));

        var ray = new Ray(new Point3f(0.5f, 0.5f, -1f), new Vector3f(0, 0, 1));
        renderer.executeCPU(new Ray[] {ray}, new int[] {0});
        renderer.executeCPU(new Ray[] {ray}, new int[] {0});

        assertEquals(2 * steppingNs, renderer.getCPUTimeNs());
    }

    @Test
    void rejectsANullClock() {
        var tileConfig = TileConfiguration.from(SIZE, SIZE, SIZE);
        assertThrows(IllegalArgumentException.class,
                     () -> new TileBasedDispatcher(tileConfig, 0.7, (rays, dag) -> 0.5,
                                                   (rays, indices, dag, coherence) -> null, null));
    }

    private static Ray[] rays(int size) {
        var rays = new Ray[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                rays[y * size + x] = new Ray(new Point3f(x, y, 0), new Vector3f(0, 0, 1));
            }
        }
        return rays;
    }

    /** A hybrid executor whose kernels each move a TestClock on by a fixed number of milliseconds. */
    private static final class AdvancingExecutor implements HybridKernelExecutor {
        private final TestClock clock;
        private final long batchMs;
        private final long singleMs;
        private final long cpuMs;
        int batchCalls;

        AdvancingExecutor(TestClock clock, long batchMs, long singleMs, long cpuMs) {
            this.clock = clock;
            this.batchMs = batchMs;
            this.singleMs = singleMs;
            this.cpuMs = cpuMs;
        }

        @Override
        public void executeBatch(Ray[] rays, int[] rayIndices, int raysPerItem) {
            batchCalls++;
            clock.advance(batchMs);
        }

        @Override
        public void executeSingleRay(Ray[] rays, int[] rayIndices) {
            clock.advance(singleMs);
        }

        @Override
        public void executeCPU(Ray[] rays, int[] rayIndices) {
            clock.advance(cpuMs);
        }

        @Override
        public RayResult getResult(int rayIndex) {
            return new RayResult(0f, 0f, 1f, 1.0f);
        }
    }
}
