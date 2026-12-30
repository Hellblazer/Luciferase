// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What forest queries cost on eight Octrees of 1,000 entities each: with no entity moving, and whole region queries
 * while a balancer moves 4,000 entities between the trees. The times are printed and not bounded; what is asserted is
 * that every whole region answer holds every entity once. Run it with {@code -Dtest=ForestQueryBenchmarkTest}.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class ForestQueryBenchmarkTest {

    private static final int TREES = 8;
    private static final int EACH  = 1000;

    @Test
    void quietQueriesAndQueriesUnderABalancer() throws Exception {
        var ids = new SequentialLongIDGenerator();
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var indexes = new ArrayList<Octree<LongEntityID, String>>();
        var random = new Random(1);
        for (var t = 0; t < TREES; t++) {
            var index = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
            indexes.add(index);
            var treeId = forest.addTree(index);
            for (var i = 0; i < EACH; i++) {
                var p = new Point3f(1 + random.nextFloat() * 1000, 1 + random.nextFloat() * 1000,
                                    1 + random.nextFloat() * 1000);
                index.insert(new LongEntityID(t * 100_000 + i), p, (byte) 10, "c");
                forest.getTree(treeId).expandGlobalBounds(new EntityBounds(p, p));
            }
        }
        var whole = new Spatial.Cube(0, 0, 0, 1100);
        var queries = new ForestSpatialQueries<>(forest);
        try {
            quiet(forest, queries, whole);
            underABalancer(forest, indexes, whole);
        } finally {
            queries.shutdown();
        }
    }

    /** The best of several rounds of each query, after it has been warmed up. */
    private void quiet(Forest<MortonKey, LongEntityID, String> forest,
                       ForestSpatialQueries<MortonKey, LongEntityID, String> queries, Spatial.Cube whole) {
        var centre = new Point3f(500, 500, 500);
        Map<String, Supplier<Integer>> asks = new LinkedHashMap<>();
        asks.put("forest region 100", () -> forest.findEntitiesInRegion(new Spatial.Cube(450, 450, 450, 100)).size());
        asks.put("forest knn 10", () -> forest.findKNearestNeighbors(centre, 10).size());
        asks.put("queries knn 10", () -> queries.findKNearestNeighbors(centre, 10, Float.MAX_VALUE).size());
        asks.put("queries within 50", () -> queries.findEntitiesWithinDistance(centre, 50).size());
        for (var ask : asks.entrySet()) {
            for (var i = 0; i < 3000; i++) {
                ask.getValue().get();
            }
            var best = Long.MAX_VALUE;
            for (var round = 0; round < 5; round++) {
                var start = System.nanoTime();
                for (var i = 0; i < 1000; i++) {
                    ask.getValue().get();
                }
                best = Math.min(best, (System.nanoTime() - start) / 1000);
            }
            System.out.println("BENCHMARK quiet " + ask.getKey() + ": " + best / 1000.0 + " us/query");
        }
        for (var i = 0; i < 1000; i++) {
            assertEquals(TREES * EACH, forest.findEntitiesInRegion(whole).size());
        }
        var best = Long.MAX_VALUE;
        for (var round = 0; round < 200; round++) {
            var start = System.nanoTime();
            var found = forest.findEntitiesInRegion(whole);
            best = Math.min(best, System.nanoTime() - start);
            assertEquals(TREES * EACH, found.size());
        }
        System.out.println("BENCHMARK quiet whole region: " + best / 1_000_000.0 + " ms/query");
    }

    private void underABalancer(Forest<MortonKey, LongEntityID, String> forest,
                                ArrayList<Octree<LongEntityID, String>> indexes, Spatial.Cube whole)
    throws InterruptedException {
        var mover = new Thread(() -> {
            var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
            var random = new Random(2);
            for (var batch = 0; batch < 40; batch++) {
                var from = batch % TREES;
                var to = (from + 1 + random.nextInt(TREES - 1)) % TREES;
                var source = indexes.get(from);
                var chosen = source.getEntitiesWithPositions().keySet().stream().limit(100).collect(Collectors.toSet());
                balancer.executeMigration(new ForestLoadBalancer.MigrationPlan<>(0, 1, chosen, 0),
                                          Map.of(0, source, 1, indexes.get(to)),
                                          (id, position) -> position.set(source.getEntityPosition(id)));
            }
        });
        var asked = 0;
        var start = System.nanoTime();
        mover.start();
        while (mover.isAlive()) {
            var found = forest.findEntitiesInRegion(whole);
            asked++;
            assertEquals(TREES * EACH, found.size(), "every entity, while entities move");
            assertEquals(TREES * EACH, new HashSet<>(found).size(), "each once");
        }
        var elapsed = System.nanoTime() - start;
        mover.join();
        System.out.println("BENCHMARK under a balancer: 4000 moves, " + asked + " whole region queries, "
                           + elapsed / 1_000_000.0 / Math.max(1, asked) + " ms/query mean, " + elapsed / 1_000_000
                           + " ms in all");
    }
}
