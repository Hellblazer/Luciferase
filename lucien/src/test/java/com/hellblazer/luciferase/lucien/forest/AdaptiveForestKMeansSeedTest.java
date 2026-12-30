// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A k-means split depends on the positions it divides and on the forest's seed, and on nothing else. The points are
 * spread evenly, so that different starting centres end in different clusters.
 */
class AdaptiveForestKMeansSeedTest {

    private static final List<Point3f> POINTS = points();

    @Test
    void theSameTreeIsSplitTheSameWayEveryTime() {
        var first = split(POINTS, AdaptiveForestKMeansSeedTest::defaultForest);

        for (int again = 0; again < 8; again++) {
            assertEquals(first, split(POINTS, AdaptiveForestKMeansSeedTest::defaultForest));
        }
    }

    @Test
    void theSplitDoesNotDependOnTheOrderTheEntitiesArrivedIn() {
        var reversed = new ArrayList<>(POINTS);
        Collections.reverse(reversed);

        assertEquals(split(POINTS, AdaptiveForestKMeansSeedTest::defaultForest),
                     split(reversed, AdaptiveForestKMeansSeedTest::defaultForest));
    }

    @Test
    void theSeedIsTheCallersToChoose() {
        var splits = new HashSet<Set<Set<Point3f>>>();
        for (long seed = 0; seed < 8; seed++) {
            var chosen = seed;
            Function<SequentialLongIDGenerator, AdaptiveForest<MortonKey, LongEntityID, String>> create =
            ids -> new AdaptiveForest<>(ForestConfig.defaultConfig(), config(), ids, "k-means", chosen);
            var split = split(POINTS, create);
            assertEquals(split, split(POINTS, create), "seed " + seed);
            splits.add(split);
        }

        assertTrue(splits.size() > 1, "eight seeds, one split: the seed is not used");
    }

    private static List<Point3f> points() {
        var random = new Random(17);
        var points = new ArrayList<Point3f>();
        for (int i = 0; i < 64; i++) {
            points.add(new Point3f(random.nextInt(1000), random.nextInt(1000), random.nextInt(1000)));
        }
        return List.copyOf(points);
    }

    private static AdaptiveForest.AdaptationConfig config() {
        return AdaptiveForest.AdaptationConfig.builder()
                                              .subdivisionStrategy(
                                              AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS)
                                              .maxEntitiesPerTree(5)
                                              .enableAutoSubdivision(false)
                                              .enableAutoMerging(false)
                                              .build();
    }

    private static AdaptiveForest<MortonKey, LongEntityID, String> defaultForest(SequentialLongIDGenerator ids) {
        return new AdaptiveForest<>(ForestConfig.defaultConfig(), config(), ids, "k-means");
    }

    /** The positions each child holds after a tree of these points is split. */
    private static Set<Set<Point3f>> split(
    List<Point3f> points,
    Function<SequentialLongIDGenerator, AdaptiveForest<MortonKey, LongEntityID, String>> create) {
        var ids = new SequentialLongIDGenerator();
        var forest = create.apply(ids);
        try {
            var bounds = new CubicBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(1000, 1000, 1000)));
            var rootId = forest.addTree(new Octree<>(ids), TreeMetadata.builder()
                                                                       .name("root")
                                                                       .treeType(TreeMetadata.TreeType.OCTREE)
                                                                       .property("initialBounds", bounds)
                                                                       .build());
            var positions = new java.util.HashMap<LongEntityID, Point3f>();
            for (var point : points) {
                var id = ids.generateID();
                positions.put(id, point);
                forest.getTree(rootId).getSpatialIndex().insert(id, point, (byte) 10, "entity");
                forest.trackEntityInsertion(rootId, id, point);
            }

            adapt(forest);

            var clusters = new HashSet<Set<Point3f>>();
            for (var childId : forest.getTree(rootId).getChildTreeIds()) {
                var index = forest.getTree(childId).getSpatialIndex();
                clusters.add(positions.entrySet()
                                      .stream()
                                      .filter(entry -> index.containsEntity(entry.getKey()))
                                      .map(java.util.Map.Entry::getValue)
                                      .collect(Collectors.toSet()));
            }
            assertEquals(points.size(), clusters.stream().mapToInt(Set::size).sum(), "every point is in a child");
            return clusters;
        } finally {
            forest.shutdown();
        }
    }
}
