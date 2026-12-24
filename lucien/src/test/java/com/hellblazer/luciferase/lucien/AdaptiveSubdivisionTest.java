// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BulkOperationConfig#withAdaptiveSubdivision}: the split threshold grows with depth. At level 12 an index with
 * a maximum of 4 entities per node splits above 16.
 */
class AdaptiveSubdivisionTest {

    private static final byte LEVEL    = 12;
    private static final int  CAPACITY = 4;

    enum Kind {
        OCTREE, TETREE;

        AbstractSpatialIndex<?, LongEntityID, String> create(boolean adaptive) {
            var generator = new SequentialLongIDGenerator();
            AbstractSpatialIndex<?, LongEntityID, String> index = switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(generator, CAPACITY, (byte) 21);
                case TETREE -> new Tetree<LongEntityID, String>(generator, CAPACITY, (byte) 21);
            };
            index.configureBulkOperations(new BulkOperationConfig().withAdaptiveSubdivision(adaptive));
            return index;
        }
    }

    /** Points inside one level 12 cell, for the Tetree inside its type 0 tetrahedron (x >= z >= y). */
    private static List<Point3f> inOneCell(int count) {
        var random = new Random(17);
        var positions = new ArrayList<Point3f>();
        while (positions.size() < count) {
            float x = random.nextFloat() * 500, y = random.nextFloat() * 500, z = random.nextFloat() * 500;
            if (x > z + 1 && z > y + 1) {
                positions.add(new Point3f(x, y, z));
            }
        }
        return positions;
    }

    private static boolean isSplit(AbstractSpatialIndex<?, LongEntityID, String> index) {
        return IndexStructure.of(index).values().stream().anyMatch(IndexStructure.Node::split);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aDeepNodeSplitsLaterWhenAdaptive(Kind kind) {
        var fixed = kind.create(false);
        var adaptive = kind.create(true);
        var positions = inOneCell(17);
        for (var position : positions.subList(0, 16)) {
            fixed.insert(position, LEVEL, "e");
            adaptive.insert(position, LEVEL, "e");
        }
        assertTrue(isSplit(fixed), "without it, the maximum of 4 splits");
        assertFalse(isSplit(adaptive), "16 entities are within the threshold at level 12");

        adaptive.insert(positions.get(16), LEVEL, "e");

        assertTrue(isSplit(adaptive), "one more is over it");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aDeferredLoadSplitsAtTheSameThreshold(Kind kind) {
        var random = new Random(23);
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i < 2000; i++) {
            positions.add(new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000));
        }
        var incremental = kind.create(true);
        positions.forEach(position -> incremental.insert(position, LEVEL, "e"));
        var deferred = kind.create(true);
        deferred.configureBulkOperations(new BulkOperationConfig().withAdaptiveSubdivision(true)
                                                                  .withDeferredSubdivision(true));

        deferred.insertBatch(positions, Collections.nCopies(positions.size(), "e"), LEVEL);

        assertTrue(isSplit(incremental), "precondition");
        assertEquals(IndexStructure.of(incremental), IndexStructure.of(deferred));
    }

    @Test
    void theStackBuilderTakesTheSetting() {
        var config = new BulkOperationConfig().withAdaptiveSubdivision(true);
        assertFalse(config.getStackBuilderConfig().isUseAdaptiveSubdivision(), "precondition: the builder's is off");

        new Octree<LongEntityID, String>(new SequentialLongIDGenerator()).configureBulkOperations(config);

        assertTrue(config.getStackBuilderConfig().isUseAdaptiveSubdivision());
    }
}
