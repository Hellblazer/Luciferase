// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node the index takes back out of its pool, after more churn than the pool preallocates, answers for the cell it is
 * now filed under, with nothing left of the one it was made for.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PooledNodeQueryTest {

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        private AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids);
                case TETREE -> new Tetree<LongEntityID, String>(ids);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids);
                case PRISM -> new Prism<LongEntityID, String>(ids, 65_536, 21);
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aPlaneQueryFindsAPointFiledInAReusedNode(Index kind) {
        var index = kind.create();
        var old = churn(index, kind);
        assertTrue(old > 200, "nodes before the removals: " + old);

        var probe = index.insert(new Point3f(5000, 5000, 5000), kind.level, "probe");

        // 1100 from the probe, and short of its cell
        var hits = index.planeIntersectAll(Plane3D.parallelToXY(3900), 1500);
        assertEquals(1, hits.size(), "hits");
        assertEquals(probe, hits.getFirst().entityId());
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aRegionQueryFindsABoxFiledInAReusedNode(Index kind) {
        var index = kind.create();
        churn(index, kind);

        var position = new Point3f(5000, 5000, 5000);
        var id = new LongEntityID(100_000);
        index.insert(id, position, kind.level, "box",
                     new EntityBounds(new Point3f(4000, 4000, 4000), new Point3f(9000, 9000, 9000)));

        assertTrue(index.entitiesInRegion(new Spatial.Cube(8990, 8990, 8990, 5)).contains(id));
    }

    /**
     * Fill the index past the pool's preallocation with points and boxes, query them, remove them, and file others
     * elsewhere in the released nodes.
     *
     * @return the nodes there were before the removals
     */
    private static long churn(AbstractSpatialIndex<?, LongEntityID, String> index, Index kind) {
        var old = new ArrayList<LongEntityID>();
        for (int i = 0; i < 900; i++) {
            var p = new Point3f(1000 + (i % 10) * 2500, 1000 + (i / 10 % 10) * 2500, 30_000 + (i / 100) * 2500);
            var id = new LongEntityID(10_000 + i);
            var bounds = i % 3 == 0 ? new EntityBounds(p, 200, 200, 200) : null;
            index.insert(id, p, kind.level, "old", bounds);
            old.add(id);
        }
        var nodes = index.nodes().count();
        // queries that make each node keep its cell's box and the union of its bounds
        index.planeIntersectAll(Plane3D.parallelToXY(100), 1);
        index.entitiesInRegion(new Spatial.Cube(60_000, 60_000, 100, 10));
        old.forEach(index::removeEntity);
        for (int i = 0; i < 200; i++) {
            index.insert(new LongEntityID(20_000 + i),
                         new Point3f(1000 + (i % 10) * 2500, 1000 + (i / 10) * 1200, 60_000), kind.level, "filler");
        }
        return nodes;
    }
}
