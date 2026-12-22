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
package com.hellblazer.luciferase.esvo.dag.cache;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.dag.*;
import com.hellblazer.luciferase.render.SteppingClock;
import com.hellblazer.luciferase.sparse.core.CoordinateSpace;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DAGCache times each put and get with the injected Clock (Luciferase-c79fg).
 */
@Timeout(60)
class DAGCacheClockTest {

    @Test
    void averageAccessTimeIsTheClockInterval() {
        // Each access reads the clock twice, once at the start and once when it records the time.
        var cache = new DAGCache(4, CacheEvictionPolicy.LRU, SteppingClock.nanos(2_000_000L));

        cache.put("a", new StubDAGData(10));
        cache.get("a");
        cache.get("missing");

        assertEquals(2.0f, cache.getStats().averageAccessTimeMs(), 1e-6f);
    }

    @Test
    void rejectsANullClock() {
        assertThrows(NullPointerException.class, () -> new DAGCache(1, CacheEvictionPolicy.LRU, null));
    }

    private static class StubDAGData implements DAGOctreeData {
        private final int nodeCount;

        StubDAGData(int nodeCount) {
            this.nodeCount = nodeCount;
        }

        @Override
        public int nodeCount() {
            return nodeCount;
        }

        @Override
        public ESVONodeUnified[] nodes() {
            return new ESVONodeUnified[nodeCount];
        }

        @Override
        public PointerAddressingMode getAddressingMode() {
            return PointerAddressingMode.ABSOLUTE;
        }

        @Override
        public DAGMetadata getMetadata() {
            return new DAGMetadata(nodeCount, nodeCount, 8, 0, Map.of(), Duration.ZERO,
                                   HashAlgorithm.SHA256, CompressionStrategy.BALANCED, 0L);
        }

        @Override
        public float getCompressionRatio() {
            return 1.0f;
        }

        @Override
        public ByteBuffer nodesToByteBuffer() {
            return ByteBuffer.allocate(nodeCount * 8);
        }

        @Override
        public int[] getChildPointers() {
            return new int[0];
        }

        @Override
        public int[] getPageBases() {
            return new int[1];
        }

        @Override
        public int[] getFarPointers() {
            return new int[0];
        }

        @Override
        public CoordinateSpace getCoordinateSpace() {
            return CoordinateSpace.UNIT_CUBE;
        }

        @Override
        public int sizeInBytes() {
            return nodeCount * 8;
        }

        @Override
        public int maxDepth() {
            return 1;
        }

        @Override
        public int leafCount() {
            return 0;
        }

        @Override
        public int internalCount() {
            return nodeCount;
        }
    }
}
