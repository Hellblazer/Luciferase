// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.collision.BoxShape;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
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
import java.util.Collections;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a stack-based tree build stores was asked for at the build's start level, whatever level the build files it at: a
 * change of its box files it for that level.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class StackBuilderLevelTest {

    private static final byte LEVEL = 5;

    enum Index {
        OCTREE, TETREE, SFC_ARRAY, PYRAMID, PRISM;

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            var spanning = EntitySpanningPolicy.withSpanning();
            return switch (this) {
                case OCTREE -> new Octree<>(ids, 2, (byte) 21, spanning);
                case TETREE -> new Tetree<>(ids, 2, (byte) 21, spanning);
                case SFC_ARRAY -> new SFCArrayIndex<>(ids, 2, (byte) 21, spanning);
                case PYRAMID -> new PyramidIndex<>(ids, 2, (byte) 21, spanning);
                case PRISM -> new Prism<>(ids, 1 << 21, 21);
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aTopDownBuildRecordsItsStartLevel(Index kind) {
        check(kind, StackBasedTreeBuilder.BuildStrategy.TOP_DOWN);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aBottomUpBuildRecordsItsStartLevel(Index kind) {
        check(kind, StackBasedTreeBuilder.BuildStrategy.BOTTOM_UP);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aHybridBuildRecordsItsStartLevel(Index kind) {
        check(kind, StackBasedTreeBuilder.BuildStrategy.HYBRID);
    }

    private void check(Index kind, StackBasedTreeBuilder.BuildStrategy strategy) {
        var index = kind.create();
        index.configureTreeBuilder(StackBasedTreeBuilder.defaultConfig()
                                                        .withStrategy(strategy)
                                                        .withAdaptiveSubdivision(true));
        var random = new Random(499);
        var positions = new ArrayList<Point3f>();
        // two clusters, each in one cell of the start level, and points spread out
        for (var i = 0; i < 40; i++) {
            var spread = i < 30 ? 2000f : 500_000f;
            var base = i < 15 ? 100_000f : 300_000f;
            positions.add(new Point3f(base + random.nextFloat() * spread, base + random.nextFloat() * spread,
                                      base + random.nextFloat() * spread));
        }

        index.buildTreeStackBased(positions, Collections.nCopies(positions.size(), "a"), LEVEL);

        var built = index.getEntitiesWithPositions();
        assertEquals(positions.size(), built.size());
        built.forEach((id, at) -> {
            assertEquals(LEVEL, index.getEntityManager().getInsertLevel(id), "the level asked of " + id);
            index.setCollisionShape(id, new BoxShape(new Point3f(at), 10, 10, 10));
            assertTrue(index.lookup(at, LEVEL).contains(id), "found after a reshape: " + id);
            assertEquals(LEVEL, index.getEntityManager().getInsertLevel(id), "the level asked of " + id);
        });
    }
}
