// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ForestSpatialQueries#findEntitiesWithinDistance} against a scan of every entity, on trees 64 wide
 * (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestWithinDistanceOracleTest {

    @ParameterizedTest(name = "trees={0}")
    @ValueSource(ints = { 1, 3 })
    void withinDistanceFindsWhatAScanFinds(int trees) {
        var random = new Random(0x40_40);
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var ids = new SequentialLongIDGenerator();
        var entities = new ForestEntityManager<MortonKey, LongEntityID, String>(forest, ids);
        var positions = new HashMap<LongEntityID, Point3f>();
        var treeIds = new String[trees];
        for (int tree = 0; tree < trees; tree++) {
            treeIds[tree] = ForestTestUtil.addTreeWithBounds(forest, new Octree<>(ids), new EntityBounds(
            new Point3f(64 * tree, 0, 0), new Point3f(64 * (tree + 1), 64, 64)), "tree_" + tree);
        }
        for (int tree = 0; tree < trees; tree++) {
            var index = forest.getTree(treeIds[tree]);
            for (int i = 0; i < 200; i++) {
                var id = (LongEntityID) ids.generateID();
                var position = new Point3f(64 * tree + random.nextFloat() * 64, random.nextFloat() * 64,
                                           random.nextFloat() * 64);
                positions.put(id, position);
                if (i % 2 == 0) {
                    // the forest's own insert, which files at level 0
                    entities.insertInto(treeIds[tree], id, "e", position, null);
                } else {
                    // and nodes of many sizes, down to cells of one unit
                    index.getSpatialIndex().insert(id, position, (byte) (10 + random.nextInt(12)), "e");
                    index.expandGlobalBounds(new EntityBounds(position, position));
                }
            }
        }
        var queries = new ForestSpatialQueries<>(forest);
        try {
            // a few radii, used again and again: an answer remembered for one center must not serve another near it
            var radii = new float[] { 4, 20, 50 };
            for (int q = 0; q < 300; q++) {
                var center = new Point3f(random.nextFloat() * 64 * trees, random.nextFloat() * 64,
                                         random.nextFloat() * 64);
                var radius = radii[q % radii.length];
                var expected = new HashSet<LongEntityID>();
                positions.forEach((id, position) -> {
                    if (center.distance(position) <= radius) {
                        expected.add(id);
                    }
                });

                var found = queries.findEntitiesWithinDistance(center, radius);

                assertEquals(expected, new HashSet<>(found), "query " + q + " at " + center + " radius " + radius);
                assertEquals(expected.size(), found.size(), "no id twice");
            }
        } finally {
            queries.shutdown();
        }
    }
}
