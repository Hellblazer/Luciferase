// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A crowded tree that cannot be split is checked again and again, by insertions and by the periodic analysis. It is
 * logged when it is first refused, and again only when something about the refusal changes.
 */
class AdaptiveForestRefusalLogTest {

    private final SequentialLongIDGenerator                       idGenerator = new SequentialLongIDGenerator();
    private final List<LongEntityID>                              inserted    = new ArrayList<>();
    private       AdaptiveForest<MortonKey, LongEntityID, String> forest;
    private       LoggedErrors                                    errors;
    private       String                                          treeId;

    @BeforeEach
    void setUp() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL)
                                                    .maxEntitiesPerTree(5)
                                                    .minTreeVolume(0)
                                                    .densityCheckInterval(1)
                                                    .enableAutoSubdivision(true)
                                                    .enableAutoMerging(false)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "refusal-log");
        errors = new LoggedErrors();
        treeId = forest.addTree(new Octree<>(idGenerator));
    }

    @AfterEach
    void shutdown() {
        errors.close();
        forest.shutdown();
    }

    @Test
    void aRefusedTreeIsLoggedOnceWhileNothingChanges() {
        insert(30);
        analyse(3);

        assertEquals(1, errors.messages().size(), errors.messages().toString());
        assertTrue(errors.messages().get(0).contains("no cube bounds"), errors.messages().get(0));
        assertThrows(IllegalStateException.class, forest::checkAndAdapt, "the caller who asks is still told");
        assertThrows(IllegalStateException.class, forest::checkAndAdapt);
    }

    @Test
    void itIsLoggedAgainWhenTheReasonChanges() {
        insert(30);

        forest.getTree(treeId)
              .setTreeBounds(new CubicBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(1000, 1000, 1000))));
        analyse(3);
        insert(3);

        assertEquals(2, errors.messages().size(), errors.messages().toString());
        assertTrue(errors.messages().get(1).contains("not a power of two"), errors.messages().get(1));
    }

    @Test
    void itIsLoggedAgainWhenItIsCrowdedAgain() {
        insert(30);
        inserted.forEach(id -> forest.trackEntityRemoval(treeId, id));
        inserted.clear();

        insert(30);
        analyse(3);

        assertEquals(2, errors.messages().size(), errors.messages().toString());
    }

    private void analyse(int times) {
        for (int i = 0; i < times; i++) {
            forest.performDensityAnalysis();
        }
    }

    private void insert(int count) {
        for (int i = 0; i < count; i++) {
            var id = idGenerator.generateID();
            forest.trackEntityInsertion(treeId, id, new Point3f(10 + i, 10, 10));
            inserted.add(id);
        }
    }
}
