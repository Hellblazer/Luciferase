// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A batch stored before its tree was split stands: its entities are in the children, and the refusal of its ghost update
 * is not the caller's to hear, who would insert them again (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class StandingBatchSplitTest extends ForestLockFixture {

    /** An octree that does what it is told before its next ghost update. A split makes its children of its class. */
    private static final class Splittable extends Octree<LongEntityID, String> {
        private Runnable beforeGhostUpdate;

        private Splittable(EntityIDGenerator<LongEntityID> ids) {
            super(ids);
        }

        @Override
        protected void triggerGhostUpdateAfterAdaptation() {
            var hook = beforeGhostUpdate;
            beforeGhostUpdate = null;
            if (hook != null) {
                hook.run();
            }
            super.triggerGhostUpdateAfterAdaptation();
        }
    }

    @Test
    void aBatchStoredBeforeItsTreeWasSplitStands() {
        create(10_000, 1, false, false);
        var index = new Splittable(idGenerator);
        var bounds = new CubicBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(1_024, 1_024, 1_024)));
        var root = forest.addTree(index, TreeMetadata.builder()
                                                     .name("r")
                                                     .treeType(TreeMetadata.TreeType.OCTREE)
                                                     .property("initialBounds", bounds)
                                                     .build());
        dynamic = new DynamicForestManager<>(forest, manager, () -> new Splittable(idGenerator));
        eight(root);
        var positions = IntStream.range(0, 8).mapToObj(i -> new Point3f(50 + 100 * i, 60, 70)).toList();
        index.beforeGhostUpdate = () -> {
            assertTrue(dynamic.splitTree(forest.getTree(root)));
            index.insert(new Point3f(1, 1, 1), (byte) 10, "refused"); // as the ghost layer's own write lock is
        };

        assertDoesNotThrow(() -> index.insertBatch(positions, Collections.nCopies(8, "batch"), (byte) 10));

        var refused = assertThrows(IllegalStateException.class,
                                   () -> index.insert(new Point3f(1, 1, 1), (byte) 10, "late"));
        assertTrue(refused.getMessage().contains("split"), refused.getMessage());
        var held = forest.getAllTrees()
                         .stream()
                         .filter(tree -> !tree.isSubdivided())
                         .mapToInt(tree -> tree.getSpatialIndex().entityCount())
                         .sum();
        assertEquals(16, held, "the eight that were there and the eight of the batch, in the children");
    }
}
