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
import java.util.LinkedHashMap;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A nearest-neighbour search goes by positions, and reports what a scan of them reports when half the entities are boxes
 * that a small spanning limit files in cells far coarser than the level asked for.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CoarsenedBoxKnnOracleTest {

    enum Index {
        // the prism takes positions below x + y = its world size, the others anywhere in the cube asked for
        OCTREE(60_000, (byte) 10), TETREE(60_000, (byte) 10), SFC_ARRAY(60_000, (byte) 10), PYRAMID(60_000, (byte) 10),
        PRISM(28_000, (byte) 5);

        private final float span;
        private final byte  level;

        Index(float span, byte level) {
            this.span = span;
            this.level = level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            return SmallSpanLimit.apply(switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 4, (byte) 21);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 4, (byte) 21);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 4, (byte) 21);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 4, (byte) 21);
                case PRISM -> new Prism<LongEntityID, String>(ids, 65_536, 21);
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void theNearestEntitiesAreThoseOfAScan(Index kind) {
        var random = new Random(0x447);
        var index = kind.create();
        var positions = new LinkedHashMap<LongEntityID, Point3f>();
        var coarser = 0;
        var boxes = new ArrayList<LongEntityID>();
        for (int i = 0; i < 400; i++) {
            var id = new LongEntityID(i);
            var p = new Point3f(1000 + random.nextFloat() * kind.span, 1000 + random.nextFloat() * kind.span,
                                1000 + random.nextFloat() * kind.span);
            positions.put(id, p);
            if (i % 2 == 0) {
                var half = 1500 + random.nextFloat() * 1500;
                index.insert(id, p, kind.level, "box",
                             new EntityBounds(new Point3f(p.x - half, p.y - half, p.z - half),
                                              new Point3f(p.x + half, p.y + half, p.z + half)));
                coarser += SmallSpanLimit.filedCoarser(index, id, kind.level) ? 1 : 0;
                boxes.add(id);
            } else {
                index.insert(id, p, kind.level, "point");
            }
        }
        assertTrue(SmallSpanLimit.spansWithin(index, boxes), "the boxes are spanned within the limit");
        assertTrue(coarser > 100, "boxes filed coarser: " + coarser);

        for (int query = 0; query < 60; query++) {
            var at = query % 2 == 0 ? positions.get(new LongEntityID(random.nextInt(400)))
                                    : new Point3f(1000 + random.nextFloat() * kind.span,
                                                  1000 + random.nextFloat() * kind.span,
                                                  1000 + random.nextFloat() * kind.span);
            var k = new int[] { 1, 5, 20 }[query % 3];
            var expected = positions.values().stream().map(at::distance).sorted().limit(k).toList();
            var found = new ArrayList<Float>();
            for (var id : index.kNearestNeighbors(at, k, Float.MAX_VALUE)) {
                found.add(at.distance(positions.get(id)));
            }
            assertEquals(expected, found.stream().sorted().toList(), "the " + k + " nearest to " + at);
        }
    }
}
