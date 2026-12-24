// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.performance;

import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * The cost of insert, k-NN, range and ray queries on an Octree and a Tetree, and how many entities sit in split nodes,
 * where no lookup finds them. Level 14, positions uniform in a cube 1000 wide, seeded; each time is the median of three
 * runs after a warm-up, with the four operations interleaved. It asserts nothing: it prints one row per index and size.
 * A query time is for 200 queries, and every run takes new k-NN points, so that the k-NN cache answers none of them.
 * The entities are points, which the rays do not hit: the ray time is that of the traversal.
 *
 * <p>It uses only the public API that the tree before PR 456 already had, so the same file measures both sides. The
 * "after" is commit daed5db39d59c74d0b3b6b5b3aa059f09ee6073c, or any tree this file is in. The "before" is commit
 * 8f3bbe179e62197dc7f6d0f55031507a4233e78a:
 *
 * <pre>
 * git worktree add /tmp/before 8f3bbe179e62197dc7f6d0f55031507a4233e78a
 * cp lucien/src/test/java/com/hellblazer/luciferase/lucien/performance/SplitNodeQueryCostBenchmark.java \
 *    /tmp/before/lucien/src/test/java/com/hellblazer/luciferase/lucien/performance/
 * cd /tmp/before
 * ./mvnw test -pl common,lucien -Pperformance -Dtest=SplitNodeQueryCostBenchmark \
 *        -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * and the last command again in this tree. The rows start with {@code split-node-cost}; the lucien build sends test
 * output to {@code lucien/target/surefire-reports/*SplitNodeQueryCostBenchmark-output.txt}.
 */
@Tag("performance")
class SplitNodeQueryCostBenchmark {

    private static final byte LEVEL   = 14;
    private static final int  QUERIES = 200;
    private static final int  RUNS    = 3;

    @Test
    void measure() {
        for (int size : new int[] { 10_000, 50_000 }) {
            row("Octree", size, () -> new Octree<LongEntityID, String>(new SequentialLongIDGenerator()));
            row("Tetree", size, () -> new Tetree<LongEntityID, String>(new SequentialLongIDGenerator()));
        }
    }

    private static <K extends SpatialKey<K>> void row(String name, int size,
                                                      Supplier<SpatialIndex<K, LongEntityID, String>> create) {
        var positions = points(size, 42);
        var probes = points(QUERIES, 7);
        // one set of k-NN points for the warm-up and one for each run: a repeated query is answered from the cache
        var knnProbes = new ArrayList<List<Point3f>>();
        for (int run = 0; run <= RUNS; run++) {
            knnProbes.add(points(QUERIES, 100 + run));
        }
        var directions = points(QUERIES, 11);

        var index = load(create, positions);
        BiFunction<SpatialIndex<K, LongEntityID, String>, List<Point3f>, Integer> knn = (built, points) -> {
            var found = 0;
            for (var probe : points) {
                found += built.kNearestNeighbors(probe, 10, Float.MAX_VALUE).size();
            }
            return found;
        };
        ToIntFunction<SpatialIndex<K, LongEntityID, String>> range = built -> {
            var found = 0;
            for (var p : probes) {
                found += built.entitiesInRegion(new Spatial.Cube(p.x, p.y, p.z, 100)).size();
            }
            return found;
        };
        ToIntFunction<SpatialIndex<K, LongEntityID, String>> ray = built -> {
            var hits = 0;
            for (int i = 0; i < QUERIES; i++) {
                var direction = new Vector3f(directions.get(i));
                direction.sub(new Vector3f(500, 500, 500));
                direction.normalize();
                hits += built.rayIntersectAll(new Ray3D(probes.get(i), direction)).size();
            }
            return hits;
        };

        var held = 0;
        for (int i = 0; i < size; i++) {
            var locations = index.getEntityLocations(new LongEntityID(i));
            if (locations.stream().anyMatch(index::hasChildren)) {
                held++;
            }
        }

        // warm up
        load(create, positions);
        knn.apply(index, knnProbes.get(RUNS));
        range.applyAsInt(index);
        ray.applyAsInt(index);

        var nanos = new long[4][RUNS];
        var counts = new int[3];
        for (int run = 0; run < RUNS; run++) {
            System.gc();
            long start = System.nanoTime();
            load(create, positions);
            nanos[0][run] = System.nanoTime() - start;
            start = System.nanoTime();
            counts[0] = knn.apply(index, knnProbes.get(run));
            nanos[1][run] = System.nanoTime() - start;
            start = System.nanoTime();
            counts[1] = range.applyAsInt(index);
            nanos[2][run] = System.nanoTime() - start;
            start = System.nanoTime();
            counts[2] = ray.applyAsInt(index);
            nanos[3][run] = System.nanoTime() - start;
        }

        System.out.printf("split-node-cost %s n=%d insert=%.2fms knn=%.2fms(%d) range=%.2fms(%d) ray=%.2fms(%d) "
                          + "held-in-split-nodes=%d%n", name, size, medianMillis(nanos[0]), medianMillis(nanos[1]),
                          counts[0], medianMillis(nanos[2]), counts[1], medianMillis(nanos[3]), counts[2], held);
    }

    private static <K extends SpatialKey<K>> SpatialIndex<K, LongEntityID, String> load(
    Supplier<SpatialIndex<K, LongEntityID, String>> create, List<Point3f> positions) {
        var index = create.get();
        for (int i = 0; i < positions.size(); i++) {
            index.insert(new LongEntityID(i), positions.get(i), LEVEL, "e");
        }
        return index;
    }

    private static List<Point3f> points(int count, long seed) {
        var random = new Random(seed);
        var points = new ArrayList<Point3f>(count);
        for (int i = 0; i < count; i++) {
            points.add(new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000));
        }
        return points;
    }

    private static double medianMillis(long[] samples) {
        var sorted = samples.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2] / 1_000_000.0;
    }
}
