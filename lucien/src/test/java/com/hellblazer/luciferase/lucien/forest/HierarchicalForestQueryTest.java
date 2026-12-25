// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every query of a {@link HierarchicalForest} finds an entity of a tree that was added with it, or had it written
 * through its index (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class HierarchicalForestQueryTest {

    private static final byte LEVEL = 10;

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private final HierarchicalForest<MortonKey, LongEntityID, String> forest = new HierarchicalForest<>(ids);

    private static TreeMetadata atLevel(int level) {
        return TreeMetadata.builder()
                           .name("level" + level)
                           .treeType(TreeMetadata.TreeType.OCTREE)
                           .property("hierarchyLevel", level)
                           .build();
    }

    private void stamp(String treeId) {
        forest.getTree(treeId)
              .expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(100, 100, 100)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "added", "inserted", "moved" })
    void everyQueryFindsIt(String write) {
        var at = new Point3f(5_000, 5_000, 5_000);
        var tree = new Octree<LongEntityID, String>(ids);
        LongEntityID id = null;
        if (write.equals("added")) {
            id = tree.insert(at, LEVEL, "e");
            forest.addTree(tree);
        } else {
            stamp(forest.addTree(tree));
            if (write.equals("inserted")) {
                id = tree.insert(at, LEVEL, "e");
            } else {
                id = tree.insert(new Point3f(50, 50, 50), LEVEL, "e");
                tree.updateEntity(id, at, LEVEL);
            }
        }
        forest.updateViewerPosition(at); // the finest band is the one at the viewer

        for (var mode : HierarchicalForest.QueryMode.values()) {
            assertEquals(List.of(id), forest.hierarchicalQuery(at, 50, mode), mode.toString());
        }
        assertEquals(List.of(id), forest.hierarchicalKNN(at, 1), "hierarchical k-NN");
        assertEquals(List.of(id), forest.findKNearestNeighbors(at, 1), "k-NN");
        assertEquals(List.of(id),
                     forest.findEntitiesInRegion(new Spatial.Cube(4_950, 4_950, 4_950, 100)), "region");
    }

    @Test
    void anAdaptiveQueryCountsWhatATreeHolds() {
        var at = new Point3f(5_000, 5_000, 5_000);
        var tree = new Octree<LongEntityID, String>(ids);
        var id = tree.insert(at, LEVEL, "e");
        forest.addTree(tree, atLevel(1));

        assertEquals(List.of(id), forest.hierarchicalQuery(at, 50, HierarchicalForest.QueryMode.ADAPTIVE));
    }

    /** Enough near entities at the coarsest level do not stop the search of a finer one, which may hold a nearer. */
    @Test
    void nearestNeighboursAreSoughtAtEveryLevel() {
        var query = new Point3f(1_000, 1_000, 1_000);
        var coarse = new Octree<LongEntityID, String>(ids);
        for (int i = 1; i <= 6; i++) {
            coarse.insert(new Point3f(1_000 + 10 * i, 1_000, 1_000), LEVEL, "coarse");
        }
        var fine = new Octree<LongEntityID, String>(ids);
        var nearest = fine.insert(new Point3f(1_001, 1_000, 1_000), LEVEL, "fine");
        forest.addTree(coarse, atLevel(0));
        forest.addTree(fine, atLevel(1));

        assertEquals(nearest, forest.hierarchicalKNN(query, 2).getFirst());
    }

    @Test
    void entitiesAtTheSameDistanceAreBothKept() {
        var query = new Point3f(1_000, 1_000, 1_000);
        var tree = new Octree<LongEntityID, String>(ids);
        var one = tree.insert(new Point3f(1_010, 1_000, 1_000), LEVEL, "one");
        var other = tree.insert(new Point3f(990, 1_000, 1_000), LEVEL, "other");
        forest.addTree(tree);

        assertEquals(Set.of(one, other), Set.copyOf(forest.hierarchicalKNN(query, 2)));
        assertEquals(List.of(), forest.hierarchicalKNN(query, 0));
    }

    @Test
    void aTreeThatCannotAnswerIsNotAsked() {
        var at = new Point3f(1_000, 1_000, 1_000);
        var near = new CountingOctree(ids);
        var far = new CountingOctree(ids);
        var id = near.insert(at, LEVEL, "near");
        far.insert(new Point3f(500_000, 500_000, 500_000), LEVEL, "far");
        forest.addTree(near);
        forest.addTree(far);

        assertEquals(List.of(id), forest.hierarchicalQuery(at, 50, HierarchicalForest.QueryMode.ALL_LEVELS));
        assertTrue(near.asked() > 0, "the near tree");
        assertEquals(0, far.asked(), "the far tree, within a distance");

        assertEquals(List.of(id), forest.hierarchicalKNN(at, 1));
        assertTrue(near.asked() > 0, "the near tree");
        assertEquals(0, far.asked(), "the far tree, once a nearer entity is found");
    }
}
